import { useEffect, useRef, useState } from 'react';
import { requestJson } from './api';
import { forgetPortOneOrder, loadPortOne, openPortOne, verifyPortOneOrder } from './portone';

const bookingsPath = '/api/bookings';
const queuePath = `${bookingsPath}/queue`;

function leaveQueue(session) {
  if (!session) return Promise.resolve();
  session.stopped = true;
  if (!session.leaving) {
    session.leaving = (async () => {
      const admitted = await session.joined?.catch(() => null);
      if (admitted?.token && !session.completed) {
        try {
          await requestJson(queuePath, { method: 'DELETE', token: admitted.token, keepalive: true });
        } catch (error) {
          if (![401, 404, 410].includes(error.status)) throw error;
        }
      }
    })();
    // Once the request is settled, another attempt can retry a failed withdrawal.
    session.leaving.catch(() => { session.leaving = null; });
  }
  return session.leaving;
}

function loadAvailability(offerIds, token, signal) {
  return Promise.all(offerIds.map((offerId) => requestJson(
    `${bookingsPath}/availability?offerId=${encodeURIComponent(offerId)}`,
    { token, signal },
  )));
}

export function useServerBooking(offerIds, onBooked, onClose) {
  const sessionRef = useRef(null);
  const busyRef = useRef(false);
  const paymentRef = useRef(null);
  const [attempt, setAttempt] = useState(0);
  const [queue, setQueue] = useState(null);
  const [availability, setAvailability] = useState(null);
  const [hold, setHold] = useState(null);
  const [done, setDone] = useState(null);
  const [failure, setFailure] = useState(null);
  const [busy, setBusy] = useState(false);
  const [now, setNow] = useState(() => Date.now());
  const [paymentConfig, setPaymentConfig] = useState();
  const [paymentStatus, setPaymentStatus] = useState(null);

  useEffect(() => {
    const controller = new AbortController();
    requestJson(`${bookingsPath}/payments/portone/config`, { signal: controller.signal })
      .then((config) => {
        if (!controller.signal.aborted) setPaymentConfig(config);
      })
      .catch(() => {
        if (!controller.signal.aborted) setPaymentConfig(null);
      });
    return () => controller.abort();
  }, []);

  useEffect(() => {
    const session = { stopped: false, completed: false };
    const controller = new AbortController();
    sessionRef.current = session;
    let timer;

    const update = async (state) => {
      if (session.stopped) return;
      setQueue(state);
      if (state.state === 'WAITING') {
        timer = window.setTimeout(async () => {
          if (session.stopped) return;
          try {
            await update(await requestJson(queuePath, { token: state.token, signal: controller.signal }));
          } catch (err) {
            if (!session.stopped) setFailure(err);
          }
        }, 1200);
      } else if (state.state === 'ADMITTED') {
        const seats = await loadAvailability(offerIds, state.token, controller.signal);
        if (!session.stopped) setAvailability(seats);
      } else {
        setFailure(new Error('입장 시간이 만료됐어요. 대기열에 다시 입장해 주세요.'));
      }
    };

    // React StrictMode can mount and immediately clean up an effect.
    timer = window.setTimeout(async () => {
      session.joined = requestJson(queuePath, { method: 'POST' });
      try {
        await update(await session.joined);
      } catch (err) {
        if (!session.stopped) setFailure(err);
      }
    }, 0);
    return () => {
      window.clearTimeout(timer);
      controller.abort();
      session.payment?.abort();
      if (!session.keepHold) void leaveQueue(session).catch(() => {});
    };
  }, [offerIds, attempt]);

  useEffect(() => {
    if (!hold) return undefined;
    const timer = window.setInterval(() => setNow(Date.now()), 1000);
    return () => window.clearInterval(timer);
  }, [hold]);

  const run = async (action) => {
    if (busyRef.current) return;
    busyRef.current = true;
    setBusy(true);
    setFailure(null);
    try {
      await action();
    } catch (err) {
      setFailure(err);
    } finally {
      busyRef.current = false;
      setBusy(false);
    }
  };

  const refreshAvailability = async () => {
    const data = await loadAvailability(offerIds, queue.token);
    setAvailability(data);
  };

  const holdSeats = (selections) => run(async () => {
    const legs = offerIds.map((offerId, index) => ({ offerId, seats: selections[index] }));
    try {
      const response = await requestJson(`${bookingsPath}/holds`, {
        method: 'POST', token: queue.token, body: legs.length === 1 ? legs[0] : { legs },
      });
      setNow(Date.now());
      setHold(response);
    } catch (err) {
      if (err.code === 'SEAT_UNAVAILABLE') await refreshAvailability();
      throw err;
    }
  });

  const finish = (receipt) => {
    sessionRef.current.completed = true;
    setDone(receipt);
    onBooked(receipt);
  };

  const checkPayment = async (order, signal, sdkError) => {
    setPaymentStatus('checking');
    const result = await verifyPortOneOrder(order.orderId, signal, sdkError ? 0 : undefined);
    if (result.status === 'confirmed' && result.booking) {
      forgetPortOneOrder(order.orderId);
      paymentRef.current = null;
      setPaymentStatus(null);
      finish(result.booking);
      return;
    }

    const expired = result.status === 'expired';
    const failed = result.status === 'failed';
    const retryable = failed || (sdkError && result.status === 'pending');
    if (expired || failed) {
      forgetPortOneOrder(order.orderId);
      paymentRef.current = null;
    }
    setPaymentStatus(expired ? 'expired' : retryable ? null : 'review');
    throw new Error(result.message || sdkError || '아직 카드 승인 결과를 확인하지 못했어요. 결제 결과를 다시 확인해 주세요.');
  };

  const withPaymentCheck = async (action) => {
    const session = sessionRef.current;
    const controller = new AbortController();
    session.payment = controller;
    try {
      await action(controller.signal);
    } catch (error) {
      if (controller.signal.aborted) return;
      setPaymentStatus((status) => {
        if (['pending', 'checking'].includes(status)) return 'review';
        return status === 'opening' ? null : status;
      });
      throw error;
    } finally {
      session.payment = null;
    }
  };

  const payWithPortOne = (buyerTel) => run(() => withPaymentCheck(async (signal) => {
    setPaymentStatus('opening');
    await loadPortOne();
    signal.throwIfAborted();
    const order = await requestJson(`${bookingsPath}/holds/${encodeURIComponent(hold.holdId)}/portone`, {
      method: 'POST', token: queue.token, signal, body: { buyerTel },
    });
    paymentRef.current = order;
    setNow(Date.now());
    setHold((current) => current?.holdId === hold.holdId ? { ...current, expiresAt: order.expiresAt } : current);
    setPaymentStatus('pending');
    let sdkError;
    try {
      const response = await openPortOne(order, signal);
      if (response?.code !== undefined) {
        sdkError = response.message || '결제창에서 결제를 완료하지 못했어요.';
      }
    } catch (error) {
      signal.throwIfAborted();
      sdkError = error.message || '결제창 요청을 처리할 수 없어요.';
    }
    await checkPayment(order, signal, sdkError);
  }));

  const recheckPayment = () => run(() => withPaymentCheck((signal) => checkPayment(paymentRef.current, signal)));

  const clearPayment = () => {
    if (paymentRef.current) {
      forgetPortOneOrder(paymentRef.current.orderId);
      paymentRef.current = null;
    }
    setPaymentStatus(null);
  };

  const changeSeats = () => run(async () => {
    try {
      await requestJson(`${bookingsPath}/holds/${encodeURIComponent(hold.holdId)}`, { method: 'DELETE', token: queue.token });
    } catch (err) {
      if (err.status !== 404 && err.status !== 410) throw err;
    }
    setHold(null);
    clearPayment();
    await refreshAvailability();
  });

  const holdSeconds = hold && paymentStatus !== 'expired'
    ? Math.max(0, Math.ceil((Date.parse(hold.expiresAt) - now) / 1000)) : 0;

  return {
    queue, availability, hold, done, error: failure?.message ?? '', errorStatus: failure?.status,
    searchRequired: ['OFFER_EXPIRED', 'INVALID_ITINERARY', 'SCHEDULE_UNVERIFIABLE'].includes(failure?.code)
      || (failure?.status === 410 && !hold),
    busy, holdSeconds, holdSeats, changeSeats, paymentConfig, paymentStatus, payWithPortOne, recheckPayment,
    restart: () => run(async () => {
      await leaveQueue(sessionRef.current);
      setQueue(null);
      setAvailability(null);
      setHold(null);
      clearPayment();
      setAttempt((value) => value + 1);
    }),
    close: () => run(async () => {
      if (paymentRef.current) {
        // An unfinished payment can settle after the checkout modal is dismissed.
        sessionRef.current.keepHold = true;
        onClose({ orderId: paymentRef.current.orderId });
        return;
      }
      try {
        await leaveQueue(sessionRef.current);
      } finally {
        onClose();
      }
    }),
  };
}
