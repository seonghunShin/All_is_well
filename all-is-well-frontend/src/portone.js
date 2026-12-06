import { requestJson } from './api';

const scriptUrl = 'https://cdn.portone.io/v2/browser-sdk.js';
const returnPath = '/payment-return';
const pendingOrderKey = 'all-is-well:portone-order';
const orderIdPattern = /^[a-z0-9_-]{1,64}$/i;
let scriptRequest;

export function loadPortOne() {
  if (typeof window.PortOne?.requestPayment === 'function') return Promise.resolve();
  if (!scriptRequest) {
    scriptRequest = new Promise((resolve, reject) => {
      const script = document.createElement('script');
      script.src = scriptUrl;
      script.async = true;
      const fail = () => {
        window.clearTimeout(timer);
        script.remove();
        reject(new Error('PortOne 결제창을 불러올 수 없어요. 다시 시도해 주세요.'));
      };
      const timer = window.setTimeout(fail, 10000);
      script.onload = () => {
        if (typeof window.PortOne?.requestPayment !== 'function') return fail();
        window.clearTimeout(timer);
        resolve();
      };
      script.onerror = fail;
      document.head.append(script);
    }).catch((error) => {
      scriptRequest = null;
      throw error;
    });
  }
  return scriptRequest;
}

export function getPortOneReturn() {
  const { pathname, search } = window.location;
  let pending;
  try {
    pending = window.sessionStorage.getItem(pendingOrderKey);
  } catch {
    // Browser storage is optional.
  }
  if (pathname === '/') {
    return pending && orderIdPattern.test(pending) ? { orderId: pending } : null;
  }
  if (pathname !== returnPath) return null;
  const params = new URLSearchParams(search);
  const orderId = params.get('paymentId');
  if (!orderId || !orderIdPattern.test(orderId) || (pending && pending !== orderId)) return null;
  return { orderId, paymentError: params.has('code') };
}

export function forgetPortOneOrder(orderId) {
  try {
    if (window.sessionStorage.getItem(pendingOrderKey) === orderId) {
      window.sessionStorage.removeItem(pendingOrderKey);
    }
  } catch {
    // Browser storage is optional.
  }
}

export function openPortOne({ orderId, expiresAt, request }, signal) {
  signal.throwIfAborted();
  const remainingTime = Math.min(Date.parse(expiresAt) - Date.now(), 180000);
  if (typeof orderId !== 'string' || !orderIdPattern.test(orderId)
    || request?.paymentId !== orderId || !(remainingTime > 0)) {
    throw new Error('결제 요청이 만료됐거나 올바르지 않아요. 좌석 선점을 확인해 주세요.');
  }
  try {
    window.sessionStorage.setItem(pendingOrderKey, orderId);
  } catch {
    // Mobile return can still verify the order using the active login session.
  }

  const redirectUrl = new URL(returnPath, window.location.origin).href;
  return new Promise((resolve, reject) => {
    const settle = (finish, value) => {
      window.clearTimeout(timer);
      signal.removeEventListener('abort', abort);
      finish(value);
    };
    const abort = () => settle(reject, signal.reason);
    const timer = window.setTimeout(() => settle(resolve, undefined), remainingTime);
    signal.addEventListener('abort', abort, { once: true });
    Promise.resolve().then(() => window.PortOne.requestPayment({ ...request, redirectUrl }))
      .then((result) => settle(resolve, result), (error) => settle(reject, error));
  });
}

export async function verifyPortOneOrder(orderId, signal, wait = 12000) {
  const deadline = Date.now() + wait;
  while (true) {
    signal.throwIfAborted();
    try {
      const result = await requestJson(`/api/bookings/payments/${encodeURIComponent(orderId)}/portone/verify`, {
        method: 'POST', signal, timeout: 7500,
      });
      if (!['pending', 'processing'].includes(result.status) || Date.now() >= deadline) return result;
    } catch (error) {
      if (signal.aborted || ![0, 502, 503, 504].includes(error.status) || Date.now() >= deadline) {
        throw error;
      }
    }
    await new Promise((resolve) => window.setTimeout(resolve, 1500));
  }
}
