import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import AdminPage from './AdminPage.jsx';
import DestinationBanner from './DestinationBanner.jsx';
import { requestJson } from './api';
import { forgetPortOneOrder, getPortOneReturn, verifyPortOneOrder } from './portone';
import { useServerBooking } from './useServerBooking';

// 공항 목록 (Ignav는 3글자 IATA 코드를 사용합니다)
const AIRPORTS = [
  // 🇰🇷 국내
  { name: '인천 (ICN)', id: 'ICN', type: '대한민국' },
  { name: '김포 (GMP)', id: 'GMP', type: '대한민국' },
  { name: '김해/부산 (PUS)', id: 'PUS', type: '대한민국' },
  { name: '제주 (CJU)', id: 'CJU', type: '대한민국' },
  { name: '대구 (TAE)', id: 'TAE', type: '대한민국' },
  { name: '청주 (CJJ)', id: 'CJJ', type: '대한민국' },
  { name: '무안 (MWX)', id: 'MWX', type: '대한민국' },
  { name: '광주 (KWJ)', id: 'KWJ', type: '대한민국' },
  { name: '여수 (RSU)', id: 'RSU', type: '대한민국' },
  { name: '울산 (USN)', id: 'USN', type: '대한민국' },
  { name: '양양 (YNY)', id: 'YNY', type: '대한민국' },
  { name: '포항경주 (KPO)', id: 'KPO', type: '대한민국' },
  { name: '사천 (HIN)', id: 'HIN', type: '대한민국' },
  { name: '군산 (KUV)', id: 'KUV', type: '대한민국' },
  { name: '원주 (WJU)', id: 'WJU', type: '대한민국' },
  // 🇯🇵 일본
  { name: '도쿄/하네다 (HND)', id: 'HND', type: '일본' },
  { name: '도쿄/나리타 (NRT)', id: 'NRT', type: '일본' },
  { name: '오사카/간사이 (KIX)', id: 'KIX', type: '일본' },
  { name: '후쿠오카 (FUK)', id: 'FUK', type: '일본' },
  { name: '삿포로 (CTS)', id: 'CTS', type: '일본' },
  { name: '오키나와 (OKA)', id: 'OKA', type: '일본' },
  { name: '나고야 (NGO)', id: 'NGO', type: '일본' },
  // 동아시아
  { name: '타이베이/타오위안 (TPE)', id: 'TPE', type: '동아시아' },
  { name: '가오슝 (KHH)', id: 'KHH', type: '동아시아' },
  { name: '홍콩 (HKG)', id: 'HKG', type: '동아시아' },
  { name: '마카오 (MFM)', id: 'MFM', type: '동아시아' },
  { name: '베이징 (PEK)', id: 'PEK', type: '동아시아' },
  { name: '상하이 (PVG)', id: 'PVG', type: '동아시아' },
  // 동남아
  { name: '방콕 (BKK)', id: 'BKK', type: '동남아' },
  { name: '다낭 (DAD)', id: 'DAD', type: '동남아' },
  { name: '하노이 (HAN)', id: 'HAN', type: '동남아' },
  { name: '호치민 (SGN)', id: 'SGN', type: '동남아' },
  { name: '나트랑 (CXR)', id: 'CXR', type: '동남아' },
  { name: '세부 (CEB)', id: 'CEB', type: '동남아' },
  { name: '싱가포르 (SIN)', id: 'SIN', type: '동남아' },
  { name: '발리 (DPS)', id: 'DPS', type: '동남아' },
  // 미주/대양주/유럽
  { name: '괌 (GUM)', id: 'GUM', type: '미주/대양주' },
  { name: '사이판 (SPN)', id: 'SPN', type: '미주/대양주' },
  { name: '호놀룰루 (HNL)', id: 'HNL', type: '미주/대양주' },
  { name: '로스앤젤레스 (LAX)', id: 'LAX', type: '미주/대양주' },
  { name: '뉴욕 (JFK)', id: 'JFK', type: '미주/대양주' },
  { name: '시드니 (SYD)', id: 'SYD', type: '미주/대양주' },
  { name: '파리 (CDG)', id: 'CDG', type: '유럽/중동' },
  { name: '런던 (LHR)', id: 'LHR', type: '유럽/중동' },
  { name: '프랑크푸르트 (FRA)', id: 'FRA', type: '유럽/중동' },
];

const CABINS = [
  { id: 'economy', label: '일반석' },
  { id: 'premium_economy', label: '프리미엄 일반석' },
  { id: 'business', label: '비즈니스석' },
  { id: 'first', label: '일등석' },
];

// ───────── 유틸 ─────────
// toISOString()은 UTC 기준이라 한국 오전엔 어제 날짜가 나오므로 로컬 날짜로 직접 만듭니다.
function dateFromToday(offsetDays = 0) {
  const d = new Date();
  d.setDate(d.getDate() + offsetDays);
  const mm = String(d.getMonth() + 1).padStart(2, '0');
  const dd = String(d.getDate()).padStart(2, '0');
  return `${d.getFullYear()}-${mm}-${dd}`;
}

function formatPrice(amount, currency) {
  try {
    return new Intl.NumberFormat('ko-KR', { style: 'currency', currency, maximumFractionDigits: 0 }).format(amount);
  } catch {
    return `${Math.round(amount).toLocaleString()} ${currency}`;
  }
}

function formatDuration(min) {
  if (min == null) return '-';
  const h = Math.floor(min / 60);
  const m = min % 60;
  if (!h) return `${m}분`;
  return m ? `${h}시간 ${m}분` : `${h}시간`;
}

// Ignav 응답(itinerary) → 화면용 객체
function normalizeItinerary(it) {
  const segs = it.outbound?.segments ?? [];
  const first = segs[0];
  const last = segs[segs.length - 1];
  const depLocal = first?.departure_time_local ?? '';
  const arrLocal = last?.arrival_time_local ?? '';
  const dayDiff =
    depLocal && arrLocal
      ? Math.round((Date.parse(arrLocal.slice(0, 10)) - Date.parse(depLocal.slice(0, 10))) / 86400000)
      : 0;

  return {
    id: it.ignav_id,
    offerId: it.booking_offer_id,
    route: `${first?.departure_airport ?? '?'} → ${last?.arrival_airport ?? '?'}`,
    date: depLocal.slice(0, 10),
    airline: it.outbound?.carrier ?? first?.operating_carrier_name ?? first?.marketing_carrier_code ?? '항공사 정보 없음',
    flightNums: segs
      .map((s) => `${s.marketing_carrier_code ?? ''}${s.flight_number ?? ''}`)
      .filter(Boolean)
      .join(', '),
    depLocal,
    arrLocal,
    from: first?.departure_airport,
    to: last?.arrival_airport,
    departureUtc: first?.departure_time_utc,
    arrivalUtc: last?.arrival_time_utc,
    depTime: depLocal.slice(11, 16),
    arrTime: arrLocal.slice(11, 16),
    dayDiff,
    durationMin: it.outbound?.duration_minutes ?? null,
    stops: Math.max(0, segs.length - 1),
    via: segs.slice(1).map((s) => s.departure_airport),
    price: it.price?.amount ?? 0,
    currency: it.price?.currency ?? 'KRW',
    selfTransfer: Boolean(it.requires_self_transfer),
    bags: it.bags ?? null,
  };
}

function postJson(url, body, signal) {
  return requestJson(url, { method: 'POST', body, signal, timeout: 35000 });
}

// ───────── 스타일 ─────────
const fieldStyle = {
  width: '100%',
  padding: '14px',
  borderRadius: '10px',
  border: '2px solid #cbd5e1',
  fontWeight: 'bold',
  fontSize: '16px',
  boxSizing: 'border-box',
  background: '#fff',
};
const labelStyle = { display: 'block', fontWeight: 'bold', marginBottom: '6px' };
const inputStyle = {
  width: '100%',
  padding: '12px',
  borderRadius: '8px',
  border: '1px solid #cbd5e1',
  marginBottom: '12px',
  boxSizing: 'border-box',
};


function sortFlights(list, sortOption) {
  const out = [...list];
  if (sortOption === 'price') out.sort((a, b) => a.price - b.price);
  else if (sortOption === 'time') out.sort((a, b) => a.depLocal.localeCompare(b.depLocal));
  else out.sort((a, b) => (a.durationMin ?? Infinity) - (b.durationMin ?? Infinity));
  return out;
}

function canReturnAfterArrival(outbound, inbound) {
  const arrival = Date.parse(outbound.arrivalUtc);
  const departure = Date.parse(inbound.departureUtc);
  if (Number.isFinite(arrival) && Number.isFinite(departure)) return departure > arrival;
  const arrivalDate = new Date(`${outbound.date}T00:00:00Z`);
  if (!Number.isFinite(arrivalDate.getTime())) return true;
  arrivalDate.setUTCDate(arrivalDate.getUTCDate() + (outbound.dayDiff || 0));
  const arrivalLocal = outbound.arrLocal || `${arrivalDate.toISOString().slice(0, 10)}T${outbound.arrTime}:00`;
  return (inbound.depLocal || `${inbound.date}T${inbound.depTime}:00`) > arrivalLocal;
}

function BookingJourney({ record }) {
  const legs = record.legs?.length ? record.legs : [record];
  return legs.map((leg, index) => (
    <div key={leg.offerId || index} style={{ padding: '8px 0' }}>
      {legs.length > 1 && <strong style={{ color: '#0369a1' }}>{index === 0 ? '가는 편' : '오는 편'}</strong>}
      <div style={{ fontSize: '18px', fontWeight: 900 }}>{leg.route}</div>
      <div>{leg.date} · {leg.depTime} → {leg.arrTime}{leg.dayDiff > 0 ? ` (+${leg.dayDiff}일)` : ''}{leg.durationMin != null && ` · ${formatDuration(leg.durationMin)}`}</div>
      <div>{leg.airline} {leg.flightNums}</div>
      <div>좌석 <strong>{leg.seats?.join(', ') || '-'}</strong></div>
      {legs.length > 1 && <div>구간 금액 {formatPrice(leg.total, leg.currency || record.currency)}</div>}
    </div>
  ));
}

// ───────── 좌석 배치 ─────────
const SEAT_LAYOUTS = {
  economy: { rows: 25, cols: ['A', 'B', 'C', null, 'D', 'E', 'F'] },
  premium_economy: { rows: 12, cols: ['A', 'B', 'C', null, 'D', 'E', 'F'] },
  business: { rows: 8, cols: ['A', 'C', null, 'D', 'F'] },
  first: { rows: 4, cols: ['A', null, 'F'] },
};

function PortOneTestPayment({ config, busy, status, expired, onPay, onRecheck }) {
  const [phone, setPhone] = useState('');
  const buyerTel = phone.replace(/\D/g, '');
  const validPhone = /^0\d{8,10}$/.test(buyerTel);
  const correctOrigin = !config.origin || config.origin === window.location.origin;
  const blocked = busy || expired || status === 'review' || !correctOrigin;
  const amount = formatPrice(config.amount, 'KRW');

  return (
    <section className="portone-payment" aria-labelledby="portone-payment-title">
      <h3 id="portone-payment-title">KG이니시스 테스트 결제 (PortOne)</h3>
      <p><strong>{amount}</strong>이 실제로 카드 승인됩니다. KG이니시스 테스트 카드 승인은 당일 자정 전 자동 취소돼요. 취소 여부는 카드 내역에서 확인해 주세요.</p>
      {!correctOrigin && <p role="status">테스트 결제는 설정된 주소 {config.origin}에서 이용해 주세요.</p>}
      <label htmlFor="portone-buyer-tel">결제용 휴대전화 번호</label>
      <input id="portone-buyer-tel" type="tel" inputMode="tel" autoComplete="tel-national"
        maxLength={14} placeholder="010-0000-0000" disabled={blocked} value={phone}
        onChange={(event) => setPhone(event.target.value)} />
      <button type="button" disabled={blocked || !validPhone} onClick={() => onPay(buyerTel)}>
        {amount} 테스트 결제창 열기
      </button>
      {status === 'opening' && <p role="status">테스트 결제창을 여는 중이에요.</p>}
      {status === 'pending' && <p role="status">카드 인증이 끝나면 서버에서 결제 결과를 확인해요.</p>}
      {status === 'checking' && <p role="status">서버에서 테스트 결제 승인 여부를 확인하고 있어요.</p>}
      {status === 'review' && <button type="button" onClick={onRecheck}>결제 결과 다시 확인</button>}
    </section>
  );
}

function SeatSelectModal({ flights, cabin, passengers, bookingLinks, onBooked, onViewBookings, onRealLinks, onSearchAgain, onClose }) {
  const layout = SEAT_LAYOUTS[cabin] ?? SEAT_LAYOUTS.economy;
  const [legIndex, setLegIndex] = useState(0);
  const [selected, setSelected] = useState(() => flights.map(() => []));
  const offerIds = useMemo(() => flights.map((flight) => flight.offerId), [flights]);
  const booking = useServerBooking(offerIds, onBooked, onClose);
  const { queue, availability, hold, done, error, errorStatus, searchRequired, busy, holdSeconds,
    close, paymentConfig, paymentStatus, payWithPortOne, recheckPayment } = booking;
  const flight = flights[legIndex];
  const occupied = new Set(availability?.[legIndex]?.occupiedSeats ?? []);
  const seatFees = availability?.[legIndex]?.seatFees ?? {};
  const roundTrip = flights.length > 1;

  useEffect(() => {
    const onKey = (event) => {
      if (event.key === 'Escape') void close();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [close]);

  const toggle = (id) => {
    setSelected((prev) => {
      const current = prev[legIndex].filter((seat) => !occupied.has(seat));
      const next = current.includes(id)
        ? current.filter((seat) => seat !== id)
        : current.length < passengers ? [...current, id] : [...current.slice(1), id];
      return prev.map((seats, index) => index === legIndex ? next : seats);
    });
  };

  const rowOf = (id) => parseInt(id, 10);
  const selections = selected.map((seats, index) => seats
    .filter((seat) => availability?.[index]?.seatFees && Object.hasOwn(availability[index].seatFees, seat)
      && !availability[index].occupiedSeats.includes(seat))
    .sort((a, b) => rowOf(a) - rowOf(b) || a.localeCompare(b)));
  const sortedSeats = selections[legIndex];
  const feeTotal = hold?.seatFee ?? selections.reduce((total, seats, index) => (
    total + seats.reduce((sum, seat) => sum + (availability?.[index]?.seatFees[seat] ?? 0), 0)
  ), 0);
  const fare = hold?.fare ?? flights.reduce((sum, item) => sum + item.price, 0);
  const currency = hold?.currency ?? flights[0].currency;
  const total = hold?.total ?? fare + feeTotal;
  const ready = selections.every((seats) => seats.length === passengers);
  const currentReady = sortedSeats.length === passengers;
  const hasNextLeg = legIndex < flights.length - 1;
  const waiting = queue?.state === 'WAITING';
  const paymentAvailable = paymentConfig?.enabled && Number.isSafeInteger(paymentConfig.amount)
    && paymentConfig.amount > 0;
  let primaryLabel = `좌석 ${passengers - sortedSeats.length}개를 더 선택해주세요`;
  if (currentReady) {
    primaryLabel = hasNextLeg ? '오는 편 좌석 선택' : '가는 편 좌석을 다시 확인해 주세요';
    if (!hasNextLeg && ready) primaryLabel = roundTrip ? '왕복 좌석 함께 선점하기' : '좌석 선점하기';
  }
  if (busy) primaryLabel = '처리 중…';

  const advance = () => {
    if (hasNextLeg) return setLegIndex(legIndex + 1);
    return booking.holdSeats(selections);
  };

  const searchAgain = async () => {
    await close();
    onSearchAgain();
  };

  const seatBtn = (row, col) => {
    const id = `${row}${col}`;
    const isOcc = occupied.has(id) || !Object.hasOwn(seatFees, id);
    const isSel = !isOcc && selected.includes(id);
    const fee = seatFees[id] ?? 0;
    const tag = fee > 0 ? (row <= 3 ? '앞좌석' : '비상구석(다리 공간 넓음)') : '';
    const bg = isSel ? '#0284c7' : isOcc ? '#cbd5e1' : fee > 0 ? '#fef3c7' : '#e0f2fe';
    const border = isSel ? '#0369a1' : isOcc ? '#cbd5e1' : fee > 0 ? '#f59e0b' : '#7dd3fc';
    return (
      <button
        key={id}
        type="button"
        disabled={isOcc || Boolean(hold) || busy}
        aria-pressed={isSel}
        aria-label={`${id}번 좌석${isOcc ? ', 이미 선택됨' : ''}${tag ? `, ${tag}` : ''}${fee ? `, 추가 ${formatPrice(fee, currency)}` : ''}`}
        onClick={() => toggle(id)}
        style={{ width: '34px', height: '34px', borderRadius: '8px 8px 4px 4px', border: `2px solid ${border}`, background: bg, color: isSel ? '#fff' : '#0f172a', fontSize: '11px', fontWeight: 'bold', cursor: isOcc ? 'not-allowed' : 'pointer', padding: 0 }}
      >
        {isOcc ? '×' : col}
      </button>
    );
  };

  const legend = (bg, border, text) => (
    <span style={{ display: 'inline-flex', alignItems: 'center', gap: '6px', fontSize: '12px', color: '#475569' }}>
      <span style={{ width: '14px', height: '14px', borderRadius: '4px', background: bg, border: `2px solid ${border}`, display: 'inline-block' }} />
      {text}
    </span>
  );

  return (
    <div style={{ position: 'fixed', inset: 0, background: 'rgba(0,0,0,0.55)', display: 'flex', justifyContent: 'center', alignItems: 'center', zIndex: 100, padding: '16px' }}>
      <div role="dialog" aria-modal="true" aria-labelledby="seat-title" style={{ background: '#fff', borderRadius: '20px', width: '100%', maxWidth: '480px', maxHeight: '92vh', display: 'flex', flexDirection: 'column', overflow: 'hidden' }}>
        <div style={{ padding: '20px 24px 12px', borderBottom: '1px solid #e2e8f0', position: 'relative' }}>
          <button type="button" onClick={close} disabled={busy} aria-label="닫기" style={{ position: 'absolute', top: '14px', right: '16px', border: 'none', background: 'none', fontSize: '20px', cursor: 'pointer' }}>✕</button>
          <h2 id="seat-title" style={{ fontSize: '20px', fontWeight: 900, margin: 0 }}>{done ? '예약이 완료됐어요 (데모)' : hold ? '결제 및 예약 확정' : waiting ? '예약 입장 대기' : '좌석 선택'}</h2>
          {!hold && (
            <div style={{ color: '#475569', fontSize: '14px', marginTop: '4px' }}>
              {roundTrip && `${legIndex === 0 ? '가는 편' : '오는 편'} · `}{flight.airline} {flight.flightNums} · {flight.route} · {flight.date} {flight.depTime}
            </div>
          )}
        </div>

        {!done && !availability ? (
          <div style={{ padding: '24px', textAlign: 'center' }}>
            {error ? (
              <>
                <p role="alert" style={{ color: '#991b1b' }}>{error}</p>
                {errorStatus === 429 && <p>요청이 많아 잠시 제한됐어요. 잠시 후 다시 시도해 주세요.</p>}
                <button type="button" disabled={busy} onClick={searchRequired ? searchAgain : booking.restart}>{searchRequired ? '항공권 다시 검색' : '대기열 다시 입장'}</button>
              </>
            ) : (
              <div role="status">
                {waiting ? (
                  <>
                    <p style={{ fontSize: '16px' }}>내 대기 순번</p>
                    <strong style={{ fontSize: '36px', color: '#0369a1' }}>{queue.position}번</strong>
                    <p>순서가 되면 좌석 선택으로 자동 이동해요.</p>
                    <p style={{ color: '#64748b', fontSize: '13px' }}>닫기를 누르면 대기열에서 나가요.</p>
                  </>
                ) : <p>{queue?.state === 'ADMITTED' ? '입장이 완료됐어요. 선택한 구간의 좌석을 확인하고 있어요.' : '예약 대기열에 입장하고 있어요.'}</p>}
              </div>
            )}
          </div>
        ) : !done ? (
          <>
            {!hold && <p role="status" style={{ margin: '12px 24px 4px', fontSize: '13px', color: '#047857' }}>입장 완료 · {queue?.expiresAt ? `${new Date(queue.expiresAt).toLocaleTimeString('ko-KR')}까지 좌석을 선점해 주세요.` : '좌석을 선택해 주세요.'}</p>}
            {roundTrip && !hold && (
              <div style={{ display: 'flex', gap: '8px', padding: '8px 24px' }}>
                {flights.map((item, index) => (
                  <button key={item.offerId} type="button" disabled={busy || (index > 0 && selections[0].length !== passengers)} aria-pressed={legIndex === index} onClick={() => setLegIndex(index)} style={{ flex: 1, border: '1px solid #0284c7', borderRadius: '8px', padding: '8px', background: legIndex === index ? '#0284c7' : '#fff', color: legIndex === index ? '#fff' : '#0369a1' }}>
                    {index === 0 ? '가는 편' : '오는 편'} 좌석 ({selections[index].length}/{passengers})
                  </button>
                ))}
              </div>
            )}
            {!hold && (
              <div style={{ padding: '10px 24px 0', display: 'flex', gap: '12px', flexWrap: 'wrap' }}>
                {legend('#e0f2fe', '#7dd3fc', '선택 가능')}
                {legend('#0284c7', '#0369a1', '내 좌석')}
                {legend('#cbd5e1', '#cbd5e1', '선택 불가')}
                {Object.values(seatFees).some((fee) => fee > 0) && legend('#fef3c7', '#f59e0b', '추가 요금')}
              </div>
            )}
            <div style={{ margin: '10px 24px 0', background: '#f5f3ff', border: '1px solid #ddd6fe', color: '#5b21b6', borderRadius: '10px', padding: '8px 12px', fontSize: '12px' }}>
              ℹ 연습용 좌석 배치예요. 실제 항공권은 판매처에서 발권할 수 있어요.
            </div>
            <div style={{ padding: '6px 24px 0', fontSize: '13px', color: '#64748b' }}>
              {hold ? (holdSeconds ? `좌석 선점 남은 시간 ${holdSeconds}초` : '선점 시간이 지났어요. 좌석을 다시 선택해 주세요.') : `${passengers}명 좌석을 골라주세요. (${sortedSeats.length}/${passengers})`}
            </div>

            <div style={{ overflowY: 'auto', padding: '12px 24px', flex: 1 }}>
              {hold ? (
                <>
                  <BookingJourney record={hold} />
                  {paymentAvailable ? (
                    <PortOneTestPayment config={paymentConfig} busy={busy} status={paymentStatus}
                      expired={holdSeconds === 0} onPay={payWithPortOne} onRecheck={recheckPayment} />
                  ) : (
                    <p role="status">
                      {paymentConfig === undefined
                        ? 'PortOne 테스트 결제 설정을 확인하고 있어요.'
                        : 'PortOne 테스트 결제를 이용할 수 없어요. 결제 설정을 확인한 뒤 다시 예약해 주세요.'}
                    </p>
                  )}
                </>
              ) : <>
              <div style={{ textAlign: 'center', color: '#94a3b8', fontSize: '12px', marginBottom: '8px' }}>✈ 비행기 앞쪽</div>
              <div style={{ display: 'flex', justifyContent: 'center', gap: '6px', marginBottom: '6px' }}>
                <div style={{ width: '24px' }} />
                {layout.cols.map((c, i) =>
                  c === null ? <div key={`h${i}`} style={{ width: '22px' }} /> : <div key={c} style={{ width: '34px', textAlign: 'center', fontSize: '12px', fontWeight: 'bold', color: '#64748b' }}>{c}</div>,
                )}
              </div>
              {Array.from({ length: layout.rows }, (_, i) => i + 1).map((row) => (
                <div key={row} style={{ display: 'flex', justifyContent: 'center', alignItems: 'center', gap: '6px', marginBottom: '6px' }}>
                  <div style={{ width: '24px', textAlign: 'right', fontSize: '12px', color: '#64748b' }}>{row}</div>
                  {layout.cols.map((c, i) => (c === null ? <div key={`g${row}-${i}`} style={{ width: '22px' }} /> : seatBtn(row, c)))}
                </div>
              ))}
              </>}
            </div>

            <div style={{ borderTop: '1px solid #e2e8f0', padding: '14px 24px 18px' }}>
              {!hold && (
                <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: '14px', color: '#475569' }}>
                  <span>선택 좌석</span>
                  <strong style={{ color: '#0f172a' }}>{sortedSeats.length ? sortedSeats.join(', ') : '-'}</strong>
                </div>
              )}
              <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: '14px', color: '#475569', marginTop: '4px' }}>
                <span>{hold ? '가상 예약 금액' : `운임 ${formatPrice(fare, currency)} (성인 ${passengers}명)${feeTotal > 0 ? ` + 좌석 ${formatPrice(feeTotal, currency)}` : ''}`}</span>
                <strong style={{ color: '#dc2626', fontSize: '18px' }}>{formatPrice(total, currency)}</strong>
              </div>
              {error && <p role="alert" style={{ color: '#991b1b', fontSize: '13px' }}>{error}{errorStatus === 429 && ' 잠시 후 다시 시도해 주세요.'}</p>}
              {hold ? (
                <button type="button" disabled={busy || paymentStatus === 'review'} onClick={booking.changeSeats} style={{ marginTop: '8px', width: '100%', background: '#fff', color: '#0284c7', border: '1px solid #cbd5e1', padding: '8px', borderRadius: '8px' }}>
                  좌석 다시 선택
                </button>
              ) : (
                <button
                  type="button"
                  disabled={busy || searchRequired || !currentReady || (!hasNextLeg && !ready)}
                  onClick={advance}
                  style={{ marginTop: '12px', width: '100%', background: currentReady ? '#0284c7' : '#94a3b8', color: '#fff', border: 'none', padding: '14px', borderRadius: '10px', fontSize: '16px', fontWeight: 900, cursor: 'pointer' }}
                >
                  {primaryLabel}
                </button>
              )}
              {error && !busy && paymentStatus !== 'review' && (
                <button type="button" onClick={searchRequired ? searchAgain : () => { setSelected(flights.map(() => [])); setLegIndex(0); void booking.restart(); }} style={{ marginTop: '8px', background: 'none', border: 'none', color: '#0284c7', fontWeight: 'bold' }}>
                  {searchRequired ? '항공권 다시 검색' : '대기열 다시 입장'}
                </button>
              )}
            </div>
          </>
        ) : (
          <div style={{ padding: '24px', overflowY: 'auto' }}>
            <div style={{ textAlign: 'center', fontSize: '40px' }}>🎉</div>
            <div style={{ textAlign: 'center', color: '#64748b', marginTop: '4px' }}>예약 번호</div>
            <div style={{ textAlign: 'center', fontSize: '32px', fontWeight: 900, letterSpacing: '4px', color: '#0369a1' }}>{done.code}</div>
            <div style={{ background: '#f8fafc', borderRadius: '12px', padding: '14px 16px', marginTop: '16px', fontSize: '14px', lineHeight: 1.9 }}>
              <BookingJourney record={done} />
              <div>가상 예약 금액 {formatPrice(done.total, done.currency)}</div>
              {['inicis', 'portone'].includes(done.paymentProvider) && (
                <div><strong>KG이니시스 테스트 카드 승인 {formatPrice(done.paymentAmount, 'KRW')}</strong></div>
              )}
            </div>
            <div style={{ background: '#f5f3ff', border: '1px solid #ddd6fe', color: '#5b21b6', borderRadius: '10px', padding: '12px 14px', marginTop: '14px', fontSize: '13px' }}>
              연습용 예약이 완료됐어요. 테스트 카드 승인 취소 여부는 카드 내역에서 확인할 수 있어요.
            </div>
            <div style={{ display: 'flex', gap: '10px', marginTop: '16px' }}>
              <button type="button" onClick={onViewBookings} style={{ flex: 1, background: '#0284c7', color: '#fff', border: 'none', padding: '14px', borderRadius: '10px', fontSize: '16px', fontWeight: 900, cursor: 'pointer' }}>
                내 예약 보기
              </button>
              <button type="button" onClick={close} style={{ flex: 1, background: '#0f172a', color: '#fff', border: 'none', padding: '14px', borderRadius: '10px', fontSize: '16px', fontWeight: 900, cursor: 'pointer' }}>
                닫기
              </button>
            </div>
            {flights.map((item) => (
              <div key={item.id}>
                <button type="button" onClick={() => onRealLinks(item.id)} style={{ marginTop: '10px', width: '100%', background: '#fff', color: '#0284c7', border: '1px solid #0284c7', padding: '12px', borderRadius: '10px', fontSize: '14px', fontWeight: 900, cursor: 'pointer' }}>
                  {roundTrip ? `${item.route} 판매처 링크 보기` : '판매처에서 실제 예약하기'}
                </button>
                {bookingLinks[item.id]?.loading && <p role="status">판매처 링크를 불러오고 있어요.</p>}
                {bookingLinks[item.id]?.error && <p role="alert">{bookingLinks[item.id].error}</p>}
                {bookingLinks[item.id]?.options?.length === 0 && <p>연결 가능한 판매처 링크가 없어요.</p>}
                {bookingLinks[item.id]?.options?.map((option, index) => (
                  <p key={index}><a href={option.url} target="_blank" rel="noopener noreferrer">{option.provider_name}에서 예약하기</a></p>
                ))}
              </div>
            ))}
          </div>
        )}
      </div>
    </div>
  );
}

function MyPage({ user, bookings, loading, error, onCancel, onBack }) {
  const [confirmingCode, setConfirmingCode] = useState(null);
  const [canceling, setCanceling] = useState(false);
  const [cancelError, setCancelError] = useState('');
  const cancelRequest = useRef(false);
  const sorted = [...bookings].sort(
    (a, b) => (a.status === 'canceled') - (b.status === 'canceled') || b.bookedAt.localeCompare(a.bookedAt),
  );
  const activeCount = bookings.filter((b) => b.status === 'confirmed' && b.canCancel).length;

  const confirmCancellation = async (code) => {
    if (cancelRequest.current) return;
    cancelRequest.current = true;
    setCanceling(true);
    setCancelError('');
    try {
      await onCancel(code);
      setConfirmingCode(null);
    } catch (err) {
      setCancelError(err.message);
    } finally {
      cancelRequest.current = false;
      setCanceling(false);
    }
  };

  return (
    <section style={{ maxWidth: '800px', margin: '40px auto 80px', padding: '0 20px' }}>
      <button type="button" onClick={onBack} style={{ border: 'none', background: 'none', color: '#0284c7', fontWeight: 'bold', cursor: 'pointer', padding: 0, marginBottom: '16px', fontSize: '15px' }}>
        ← 항공권 검색으로 돌아가기
      </button>

      <div style={{ background: '#fff', border: '1px solid #e2e8f0', borderRadius: '16px', padding: '24px', display: 'flex', alignItems: 'center', gap: '16px', flexWrap: 'wrap' }}>
        <div aria-hidden="true" style={{ width: '56px', height: '56px', borderRadius: '50%', background: '#0284c7', color: '#fff', display: 'flex', alignItems: 'center', justifyContent: 'center', fontSize: '24px', fontWeight: 900 }}>
          {(user.name || '?').slice(0, 1).toUpperCase()}
        </div>
        <div style={{ flex: 1, minWidth: '180px' }}>
          <h1 style={{ fontSize: '22px', fontWeight: 900, margin: 0 }}>{user.name}님</h1>
          <div style={{ color: '#64748b', fontSize: '14px', marginTop: '2px' }}>{user.email}</div>
        </div>
        <div style={{ textAlign: 'right' }}>
          <div style={{ fontSize: '13px', color: '#64748b' }}>예정된 예약</div>
          <div style={{ fontSize: '26px', fontWeight: 900, color: '#0284c7' }}>{activeCount}건</div>
        </div>
      </div>

      <h2 style={{ fontSize: '20px', fontWeight: 900, margin: '32px 0 6px' }}>내 예약 내역</h2>
      <div style={{ fontSize: '13px', color: '#64748b', marginBottom: '16px' }}>
        연습용 예약 내역이에요. 실제 항공권은 판매처에서 직접 구매할 수 있어요.
      </div>

      {(error || cancelError) && <p role="alert" style={{ color: '#991b1b' }}>{cancelError || error}</p>}
      {loading && <p role="status">예약 내역을 불러오고 있어요.</p>}
      {!loading && !error && sorted.length === 0 && (
        <div style={{ textAlign: 'center', padding: '50px 20px', background: '#fff', border: '1px solid #e2e8f0', borderRadius: '16px' }}>
          <div style={{ fontSize: '40px' }}>🧳</div>
          <div style={{ fontSize: '18px', fontWeight: 900, marginTop: '8px' }}>아직 예약 내역이 없어요</div>
          <div style={{ color: '#64748b', marginTop: '6px' }}>항공권을 검색하고 원하는 항공편을 선택해 보세요.</div>
          <button type="button" onClick={onBack} style={{ marginTop: '16px', background: '#0284c7', color: '#fff', border: 'none', padding: '12px 24px', borderRadius: '10px', fontWeight: 900, cursor: 'pointer' }}>
            항공권 검색하러 가기
          </button>
        </div>
      )}

      <div style={{ display: 'flex', flexDirection: 'column', gap: '16px' }}>
        {sorted.map((b) => {
          const canceled = b.status === 'canceled';
          const departed = !canceled && !b.canCancel;
          const badge = canceled
            ? { text: '취소됨', bg: '#f1f5f9', color: '#64748b' }
            : departed
              ? { text: '출발 완료', bg: '#f1f5f9', color: '#64748b' }
              : { text: '예약 완료', bg: '#dcfce7', color: '#166534' };
          const cabinLabel = CABINS.find((c) => c.id === b.cabin)?.label ?? b.cabin;
          return (
            <article key={b.code} aria-label={`예약 ${b.code}`} style={{ background: '#fff', border: '1px solid #e2e8f0', borderRadius: '16px', padding: '20px 24px', opacity: canceled ? 0.7 : 1 }}>
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: '12px', flexWrap: 'wrap' }}>
                <div>
                  <span style={{ fontSize: '13px', color: '#64748b' }}>예약 번호 </span>
                  <strong style={{ fontSize: '18px', letterSpacing: '2px', color: '#0369a1', textDecoration: canceled ? 'line-through' : 'none' }}>{b.code}</strong>
                </div>
                <span style={{ background: badge.bg, color: badge.color, fontSize: '12px', fontWeight: 900, padding: '4px 10px', borderRadius: '10px' }}>{badge.text}</span>
              </div>

              <div style={{ marginTop: '14px', display: 'flex', justifyContent: 'space-between', gap: '16px', flexWrap: 'wrap' }}>
                <div style={{ flex: '1 1 220px' }}>
                  <BookingJourney record={b} />
                  {b.kind === 'real' && (
                    <div style={{ display: 'inline-block', marginTop: '6px', background: '#f5f3ff', color: '#5b21b6', fontSize: '12px', fontWeight: 'bold', padding: '2px 8px', borderRadius: '6px' }}>
                      실제 운항편 기준 · 연습 예약 (발권 안 됨)
                    </div>
                  )}
                </div>
                <div style={{ flex: '1 1 200px', fontSize: '14px', color: '#475569', lineHeight: 1.8 }}>
                  <div>👥 성인 {b.passengers}명 · {cabinLabel}</div>
                  <div>🕒 예약일 {new Date(b.bookedAt).toLocaleString('ko-KR')}</div>
                  {canceled && b.canceledAt && <div>↩ 취소일 {new Date(b.canceledAt).toLocaleString('ko-KR')}</div>}
                </div>
              </div>

              <div style={{ marginTop: '14px', paddingTop: '14px', borderTop: '1px dashed #cbd5e1', display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: '12px', flexWrap: 'wrap' }}>
                <div>
                  <span style={{ color: '#64748b', fontSize: '13px' }}>가상 예약 금액 </span>
                  <strong style={{ fontSize: '20px', color: canceled ? '#64748b' : '#dc2626', textDecoration: canceled ? 'line-through' : 'none' }}>{formatPrice(b.total, b.currency)}</strong>
                  {['inicis', 'portone'].includes(b.paymentProvider) && (
                    <p className="test-payment-receipt-note">
                      KG이니시스 테스트 카드 승인 {formatPrice(b.paymentAmount, 'KRW')}.
                      연습 예약 취소와 카드 승인 취소는 별도이며, 카드 승인 취소 여부는 카드 내역에서 확인할 수 있어요.
                    </p>
                  )}
                </div>

                {b.canCancel && (
                  confirmingCode === b.code ? (
                    <div style={{ display: 'flex', alignItems: 'center', gap: '8px', flexWrap: 'wrap' }}>
                      <span style={{ fontSize: '13px', fontWeight: 'bold', color: '#991b1b' }}>{b.legs?.length > 1 ? '가는 편과 오는 편을 함께 취소할까요?' : '정말 취소할까요?'}</span>
                      <button type="button" disabled={canceling} onClick={() => confirmCancellation(b.code)} style={{ background: '#dc2626', color: '#fff', border: 'none', padding: '8px 14px', borderRadius: '8px', fontWeight: 'bold', cursor: 'pointer' }}>{canceling ? '처리 중…' : '취소하기'}</button>
                      <button type="button" disabled={canceling} onClick={() => setConfirmingCode(null)} style={{ background: '#fff', color: '#0f172a', border: '1px solid #cbd5e1', padding: '8px 14px', borderRadius: '8px', fontWeight: 'bold', cursor: 'pointer' }}>아니요</button>
                    </div>
                  ) : (
                    <button type="button" disabled={canceling} onClick={() => { setCancelError(''); setConfirmingCode(b.code); }} style={{ background: '#fff', color: '#dc2626', border: '1px solid #fecaca', padding: '8px 16px', borderRadius: '8px', fontWeight: 'bold', cursor: 'pointer' }}>예약 취소</button>
                  )
                )}
              </div>
            </article>
          );
        })}
      </div>
    </section>
  );
}

export default function App() {
  const [params, setParams] = useState({
    trip: 'oneway',
    departure: 'ICN',
    arrival: 'NRT',
    departureDate: dateFromToday(7),
    returnDate: dateFromToday(10),
    passengers: 1,
    cabin: 'economy',
  });

  const [status, setStatus] = useState('idle'); // idle | loading | done | error
  const [errorMsg, setErrorMsg] = useState('');
  const [searchErrorStatus, setSearchErrorStatus] = useState(null);
  const [results, setResults] = useState([]);
  const [meta, setMeta] = useState(null);
  const [sortOption, setSortOption] = useState('price');
  const [directOnly, setDirectOnly] = useState(false);
  const [booking, setBooking] = useState({}); // { [ignav_id]: { open, loading, error, options } }
  const abortRef = useRef(null);
  const [searched, setSearched] = useState(null);
  const [searchLeg, setSearchLeg] = useState('outbound');
  const [outbound, setOutbound] = useState(null);
  const [seatFlight, setSeatFlight] = useState(null);
  const [paymentReturn, setPaymentReturn] = useState(getPortOneReturn);
  const [paymentReturnNotice, setPaymentReturnNotice] = useState('');
  const [paymentReturnAttempt, setPaymentReturnAttempt] = useState(0);

  const [user, setUser] = useState(null);
  const [checkingAuth, setCheckingAuth] = useState(true);
  const [accountError, setAccountError] = useState('');
  const [bookings, setBookings] = useState([]);
  const [bookingsLoading, setBookingsLoading] = useState(false);
  const [bookingsError, setBookingsError] = useState('');
  const [bookingsRefresh, setBookingsRefresh] = useState(0);
  const bookingsRequest = useRef(null);
  const [page, setPage] = useState('home'); // 'home' | 'mypage' | 'admin'
  const [authModal, setAuthModal] = useState(null); // null | 'login' | 'signup'
  const [authError, setAuthError] = useState('');
  const [authBusy, setAuthBusy] = useState(false);
  const authRequest = useRef(false);
  const [pendingAction, setPendingAction] = useState(null); // 로그인 후 이어서 실행할 예약 동작
  const [loginForm, setLoginForm] = useState({ email: '', password: '' });
  const [signupForm, setSignupForm] = useState({ name: '', email: '', password: '' });
  const checkingPaymentReturn = Boolean(paymentReturn && user && !paymentReturnNotice);

  useEffect(() => () => abortRef.current?.abort(), []);

  useEffect(() => {
    const controller = new AbortController();
    requestJson('/api/auth/me', { signal: controller.signal })
      .then((profile) => {
        if (!controller.signal.aborted) {
          setUser(profile);
          setBookingsLoading(true);
        }
      })
      .catch((error) => {
        if (!controller.signal.aborted && error.status !== 401) setAccountError(error.message);
      })
      .finally(() => {
        if (!controller.signal.aborted) setCheckingAuth(false);
      });
    return () => controller.abort();
  }, []);

  useEffect(() => {
    if (!user) return undefined;
    const controller = new AbortController();
    bookingsRequest.current = controller;
    requestJson('/api/bookings', { signal: controller.signal })
      .then((data) => {
        if (!controller.signal.aborted) setBookings(data.bookings ?? []);
      })
      .catch((error) => {
        if (controller.signal.aborted) return;
        if (error.status === 401) {
          setUser(null);
          setBookings([]);
          setSeatFlight(null);
          setPage('home');
        } else {
          setBookingsError(error.message);
        }
      })
      .finally(() => {
        if (!controller.signal.aborted) setBookingsLoading(false);
      });
    return () => controller.abort();
  }, [user, bookingsRefresh]);

  useEffect(() => {
    if (!paymentReturn || !user) return undefined;
    const controller = new AbortController();
    const { orderId, paymentError } = paymentReturn;
    verifyPortOneOrder(orderId, controller.signal, paymentError ? 0 : undefined)
      .then((result) => {
        if (controller.signal.aborted) return;
        const confirmed = result.status === 'confirmed' && result.booking;
        if (confirmed) {
          setPaymentReturnNotice(`예약이 완료됐어요. 예약 번호 ${result.booking.code}`);
          setBookingsLoading(true);
          setBookingsRefresh((value) => value + 1);
          setPage('mypage');
        } else {
          setPaymentReturnNotice(result.message || (paymentError
            ? '결제가 완료되지 않았어요. 카드 승인 내역을 확인해 주세요.'
            : '아직 카드 승인 결과를 확인하지 못했어요. 결제 결과를 다시 확인해 주세요.'));
        }
        if (confirmed || ['failed', 'expired'].includes(result.status)) {
          forgetPortOneOrder(orderId);
          window.history.replaceState(null, '', '/');
          setPaymentReturn(null);
        }
      })
      .catch((error) => {
        if (!controller.signal.aborted) setPaymentReturnNotice(error.message);
      });
    return () => controller.abort();
  }, [paymentReturn, user, paymentReturnAttempt]);

  const loadFlights = async (snapshot, leg) => {
    abortRef.current?.abort();
    const ctrl = new AbortController();
    abortRef.current = ctrl;

    setSearchLeg(leg);
    setSeatFlight(null);
    setStatus('loading');
    setErrorMsg('');
    setSearchErrorStatus(null);
    setResults([]);
    setMeta(null);
    setBooking({});

    const query = {
      origin: leg === 'inbound' ? snapshot.arr : snapshot.dep,
      destination: leg === 'inbound' ? snapshot.dep : snapshot.arr,
      departure_date: leg === 'inbound' ? snapshot.returnDate : snapshot.date,
      adults: snapshot.passengers,
      cabin_class: snapshot.cabin,
    };
    try {
      const data = await postJson('/api/flights/search', query, ctrl.signal);
      if (ctrl.signal.aborted) return;
      const list = (data.itineraries ?? []).map(normalizeItinerary).filter((f) => f.price > 0);
      setResults(list);
      setMeta({
        dep: query.origin,
        arr: query.destination,
        passengers: snapshot.passengers,
        observedAt: data.observed_at ?? null,
        cached: Boolean(data.cached),
      });
      setStatus('done');
    } catch (e) {
      if (ctrl.signal.aborted) return;
      setFail(e.message, e.status);
    }
  };

  const handleSearch = () => {
    if (!params.departureDate) return setFail('출발일을 선택해주세요.');
    if (params.departureDate < dateFromToday(0)) return setFail('지난 날짜는 조회할 수 없어요.');
    if (params.departure === params.arrival) return setFail('출발지와 도착지가 같을 수 없어요.');
    if (params.trip === 'round' && (!params.returnDate || params.returnDate < params.departureDate)) {
      return setFail('오는 날은 가는 날과 같거나 이후여야 해요.');
    }
    const snapshot = {
      dep: params.departure, arr: params.arrival, date: params.departureDate,
      returnDate: params.returnDate, trip: params.trip, passengers: params.passengers, cabin: params.cabin,
    };
    setSearched(snapshot);
    setOutbound(null);
    void loadFlights(snapshot, 'outbound');
  };

  const selectDestination = (airportCode) => {
    setParams((previous) => ({ ...previous, arrival: airportCode }));
    window.scrollTo({ top: 0, behavior: 'smooth' });
  };

  function setFail(msg, status) {
    setErrorMsg(msg);
    setSearchErrorStatus(status);
    setStatus('error');
  }

  const reselectOutbound = () => {
    setOutbound(null);
    void loadFlights(searched, 'outbound');
  };

  const toggleBooking = async (id) => {
    const cur = booking[id];
    if (cur?.loading) return;
    if (cur && !cur.error) {
      setBooking((b) => ({ ...b, [id]: { ...cur, open: !cur.open } }));
      return;
    }
    setBooking((b) => ({ ...b, [id]: { open: true, loading: true } }));
    try {
      const data = await postJson('/api/flights/booking-links', { ignav_id: id });
      setBooking((b) => ({ ...b, [id]: { open: true, loading: false, options: data.options ?? [] } }));
    } catch (e) {
      setBooking((b) => ({ ...b, [id]: { open: true, loading: false, error: e.message } }));
    }
  };

  // 정렬/필터는 화면에서만 처리 → API 크레딧을 쓰지 않습니다.
  const visible = useMemo(
    () => sortFlights(directOnly ? results.filter((f) => f.stops === 0) : results, sortOption),
    [results, directOnly, sortOption],
  );
  const lowest = visible.length ? Math.min(...visible.map((f) => f.price)) : 0;
  const currency = visible[0]?.currency ?? 'KRW';

  const saveUser = useCallback((u) => {
    bookingsRequest.current?.abort();
    setUser(u);
    setBookings([]);
    setBookingsLoading(Boolean(u));
    setBookingsError('');
    setAccountError('');
    if (!u) setPage('home');
  }, []);

  const leaveAdmin = useCallback(() => {
    saveUser(null);
    setAccountError('관리자 권한을 다시 확인하려면 로그인해 주세요.');
  }, [saveUser]);

  const runAction = (action) => {
    if (action.type === 'seat') setSeatFlight(action);
    else toggleBooking(action.id);
  };

  // 예약 관련 버튼은 모두 이 함수를 거칩니다: 로그인 상태면 바로 실행, 아니면 로그인 창을 먼저 띄움
  const requireLogin = (action) => {
    if (checkingAuth) return;
    if (user) return runAction(action);
    setPendingAction(action);
    setAuthError('');
    setAuthModal('login');
  };

  const closeAuth = () => {
    if (authRequest.current) return;
    setAuthModal(null);
    setPendingAction(null);
    setAuthError('');
    setLoginForm({ email: '', password: '' });
    setSignupForm({ name: '', email: '', password: '' });
  };

  const completeAuth = (u) => {
    saveUser(u);
    setAuthModal(null);
    setAuthError('');
    setLoginForm({ email: '', password: '' });
    setSignupForm({ name: '', email: '', password: '' });
    const action = pendingAction;
    setPendingAction(null);
    if (action) runAction(action); // 로그인 직전에 누른 예약을 이어서 진행
  };

  const logout = async () => {
    if (authRequest.current) return;
    authRequest.current = true;
    setAuthBusy(true);
    try {
      await requestJson('/api/auth/logout', { method: 'POST' });
      saveUser(null);
      setSeatFlight(null);
      setBooking({});
    } catch (error) {
      setAccountError(error.message);
    } finally {
      authRequest.current = false;
      setAuthBusy(false);
    }
  };

  const switchAuth = (mode) => {
    if (authRequest.current) return;
    setAuthError('');
    setAuthModal(mode);
  };

  // 완료 화면의 "판매처에서 실제 예약하기": 해당 항공편 카드의 판매처 링크 목록을 열어줌
  const showLinks = (id) => {
    const cur = booking[id];
    if (cur?.loading) return;
    if (cur && !cur.error) setBooking((b) => ({ ...b, [id]: { ...cur, open: true } }));
    else toggleBooking(id);
  };

  const addBooking = (record) => {
    bookingsRequest.current?.abort();
    setBookingsLoading(false);
    setBookings((list) => [record, ...list.filter((entry) => entry.code !== record.code)]);
  };

  const openBookings = () => {
    setBookingsLoading(true);
    setBookingsError('');
    setBookingsRefresh((value) => value + 1);
    setPage('mypage');
  };

  const cancelBooking = async (code) => {
    const canceled = await requestJson(`/api/bookings/${encodeURIComponent(code)}/cancel`, { method: 'POST' });
    bookingsRequest.current?.abort();
    setBookingsLoading(false);
    setBookings((list) => list.map((entry) => entry.code === code ? canceled : entry));
  };

  const activeBookingCount = bookings.filter((b) => b.status === 'confirmed' && b.canCancel).length;
  const isAdmin = user?.role === 'admin';

  const handleAuth = async (event) => {
    event.preventDefault();
    if (authRequest.current) return;
    authRequest.current = true;
    setAuthBusy(true);
    setAuthError('');
    try {
      const profile = await requestJson(`/api/auth/${authModal}`, {
        method: 'POST', body: authModal === 'login' ? loginForm : signupForm,
      });
      completeAuth(profile);
    } catch (error) {
      setAuthError(error.message);
    } finally {
      authRequest.current = false;
      setAuthBusy(false);
    }
  };

  useEffect(() => {
    if (!authModal) return undefined;
    const onKey = (e) => e.key === 'Escape' && closeAuth();
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  });

  const sortBtn = (id, label) => (
    <button
      onClick={() => setSortOption(id)}
      style={{
        padding: '8px 16px',
        borderRadius: '8px',
        border: '1px solid #0284c7',
        background: sortOption === id ? '#0284c7' : '#fff',
        color: sortOption === id ? '#fff' : '#0284c7',
        fontWeight: 'bold',
        cursor: 'pointer',
      }}
    >
      {label}
    </button>
  );

  const isLoading = status === 'loading';
  const roundTrip = searched?.trip === 'round';
  const returning = searchLeg === 'inbound';
  const choosingOutbound = roundTrip && !returning;

  const renderFlightCard = (f, isBest) => {
    const b = booking[f.id];
    const paxText = `성인 ${meta?.passengers ?? searched?.passengers ?? 1}명 기준`;
    let selectionError = '';
    if (returning && outbound) {
      if (outbound.currency !== f.currency) selectionError = '가는 편과 같은 통화의 오는 편을 선택해 주세요.';
      else if (!canReturnAfterArrival(outbound, f)) selectionError = '가는 편 도착 이후 출발하는 오는 편을 선택해 주세요.';
    }
    const startReservation = () => {
      if (choosingOutbound) {
        setOutbound(f);
        void loadFlights(searched, 'inbound');
        return;
      }
      requireLogin({
        type: 'seat', flights: returning ? [outbound, f] : [f],
        cabin: searched.cabin, passengers: searched.passengers,
      });
    };
    let bookingLabel = user ? '예약하기' : '🔒 로그인 후 예약';
    if (roundTrip && user) bookingLabel = '왕복 예약하기';
    if (choosingOutbound) bookingLabel = '가는 편 선택';
    if (!f.offerId) bookingLabel = '연습 예약 불가';
    return (
      <div key={f.id} style={{ background: '#fff', border: isBest ? '2px solid #0284c7' : '1px solid #e2e8f0', borderRadius: '16px', padding: '24px', position: 'relative' }}>
        {isBest && <div style={{ position: 'absolute', top: '-12px', left: '24px', background: '#dc2626', color: '#fff', fontSize: '12px', fontWeight: 900, padding: '2px 10px', borderRadius: '10px' }}>최저가</div>}

        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: '16px', flexWrap: 'wrap' }}>
          <div style={{ flex: '1 1 200px' }}>
            <div style={{ fontSize: '18px', fontWeight: 900 }}>{f.airline}</div>
            <div style={{ color: '#64748b', fontSize: '14px', marginTop: '2px' }}>{f.flightNums && `편명 ${f.flightNums}`}</div>
            {f.selfTransfer && (
              <div style={{ marginTop: '6px', fontSize: '12px', fontWeight: 'bold', color: '#92400e', background: '#fef3c7', display: 'inline-block', padding: '2px 8px', borderRadius: '6px' }}>
                별도 티켓 환승 포함
              </div>
            )}
          </div>

          <div style={{ flex: '1 1 200px', textAlign: 'center' }}>
            <div style={{ fontSize: '22px', fontWeight: 900 }}>
              {f.depTime} → {f.arrTime}
              {f.dayDiff > 0 && <sup style={{ color: '#dc2626', fontSize: '12px' }}> +{f.dayDiff}일</sup>}
            </div>
            <div style={{ color: '#0284c7', fontWeight: 'bold', fontSize: '14px', marginTop: '2px' }}>
              {formatDuration(f.durationMin)} · {f.stops === 0 ? '직항' : `경유 ${f.stops}회 (${f.via.join(', ')})`}
            </div>
          </div>

          <div style={{ flex: '1 1 160px', textAlign: 'right' }}>
            <div style={{ fontSize: '26px', fontWeight: 900, color: isBest ? '#dc2626' : '#0284c7' }}>{formatPrice(f.price, f.currency)}</div>
            <div style={{ fontSize: '13px', color: '#64748b' }}>{paxText}</div>
            <button
              disabled={!f.offerId || checkingAuth || Boolean(selectionError)}
              onClick={startReservation}
              style={{ marginTop: '8px', background: '#0f172a', color: '#fff', border: 'none', padding: '10px 20px', borderRadius: '8px', fontWeight: 'bold', cursor: 'pointer' }}
            >
              {bookingLabel}
            </button>
            {user && (
              <div>
                <button
                  onClick={() => requireLogin({ type: 'links', id: f.id })}
                  style={{ marginTop: '8px', border: 'none', background: 'none', color: '#0284c7', fontWeight: 'bold', cursor: 'pointer', textDecoration: 'underline', fontSize: '13px', padding: 0 }}
                >
                  {b?.open ? '판매처 링크 닫기' : '판매처 링크 보기'}
                </button>
              </div>
            )}
          </div>
        </div>

        {selectionError && <p style={{ color: '#991b1b', marginBottom: 0 }}>{selectionError}</p>}
        {returning && outbound && !selectionError && (
          <p style={{ textAlign: 'right', color: '#0369a1', marginBottom: 0 }}>
            왕복 운임 합계 {formatPrice(outbound.price + f.price, f.currency)} · 성인 {searched.passengers}명
          </p>
        )}

        {b?.open && (
          <div style={{ marginTop: '18px', paddingTop: '16px', borderTop: '1px dashed #cbd5e1' }}>
            {b.loading && <div style={{ color: '#64748b' }}>예약 링크를 불러오는 중...</div>}
            {b.error && <div role="alert" style={{ color: '#991b1b', fontWeight: 'bold' }}>{b.error}</div>}
            {b.options && b.options.length === 0 && <div style={{ color: '#64748b' }}>이 항공편은 연결 가능한 예약 링크가 없어요.</div>}
            {b.options && b.options.length > 0 && (
              <div style={{ display: 'flex', flexDirection: 'column', gap: '10px' }}>
                {[...b.options]
                  .sort((x, y) => (x.provider_type === 'airline' ? 0 : 1) - (y.provider_type === 'airline' ? 0 : 1))
                  .map((o, i) => (
                    <div key={i} style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: '12px', flexWrap: 'wrap', background: '#f8fafc', padding: '12px 16px', borderRadius: '10px' }}>
                      <div>
                        <div style={{ fontWeight: 900 }}>
                          {o.provider_name}
                          <span style={{ marginLeft: '8px', fontSize: '12px', fontWeight: 'bold', color: o.provider_type === 'airline' ? '#047857' : '#64748b' }}>
                            {o.provider_type === 'airline' ? '항공사 직접' : o.provider_type === 'third_party' ? '여행사' : ''}
                          </span>
                        </div>
                        <div style={{ fontSize: '13px', color: '#64748b' }}>
                          {o.fare_name && `${o.fare_name} · `}
                          {o.specificity === 'search_results' ? '열리는 페이지에서 항공편을 직접 선택해야 해요' : o.specificity === 'exact_flight' ? '해당 항공편이 선택된 상태로 열려요' : ''}
                        </div>
                      </div>
                      <div style={{ display: 'flex', alignItems: 'center', gap: '12px' }}>
                        {o.price?.amount > 0 && <span style={{ fontWeight: 900 }}>{formatPrice(o.price.amount, o.price.currency)}</span>}
                        <a href={o.url} target="_blank" rel="noopener noreferrer" style={{ background: '#0284c7', color: '#fff', padding: '8px 16px', borderRadius: '8px', fontWeight: 'bold', textDecoration: 'none' }}>
                          예약하러 가기
                        </a>
                      </div>
                    </div>
                  ))}
              </div>
            )}
          </div>
        )}
      </div>
    );
  };

  return (
    <div style={{ minHeight: '100vh', backgroundColor: '#f8fafc', color: '#0f172a', fontFamily: "'Pretendard', sans-serif" }}>
      {/* Header */}
      <header style={{ backgroundColor: '#fff', borderBottom: '1px solid #e2e8f0', position: 'sticky', top: 0, zIndex: 50 }}>
        <div className="site-header-content">
          <button type="button" onClick={() => setPage('home')} aria-label="홈으로" style={{ display: 'flex', alignItems: 'center', gap: '8px', border: 'none', background: 'none', cursor: 'pointer', padding: 0 }}>
            <span style={{ fontSize: '28px' }}>🛫</span>
            <span style={{ fontSize: '22px', fontWeight: 800, color: '#0369a1' }}>All is well 항공</span>
          </button>
          {user ? (
            <div className="site-header-account">
              <span style={{ fontWeight: 600 }}>👤 {user.name}님</span>
              {isAdmin && (
                <button
                  type="button"
                  className="site-header-admin"
                  onClick={() => setPage('admin')}
                  aria-current={page === 'admin' ? 'page' : undefined}
                >
                  회원 관리
                </button>
              )}
              <button
                type="button"
                onClick={openBookings}
                aria-current={page === 'mypage' ? 'page' : undefined}
                style={{ padding: '8px 14px', borderRadius: '8px', border: '1px solid #0284c7', background: page === 'mypage' ? '#0284c7' : '#fff', color: page === 'mypage' ? '#fff' : '#0284c7', fontWeight: 'bold', cursor: 'pointer' }}
              >
                내 정보{activeBookingCount > 0 ? ` (${activeBookingCount})` : ''}
              </button>
              <button disabled={authBusy} onClick={logout} style={{ padding: '8px 14px', borderRadius: '8px', border: '1px solid #cbd5e1', background: '#fff', cursor: 'pointer' }}>로그아웃</button>
            </div>
          ) : (
            <div style={{ display: 'flex', gap: '8px' }}>
              <button disabled={checkingAuth} onClick={() => setAuthModal('login')} style={{ padding: '8px 16px', borderRadius: '8px', border: '1px solid #0284c7', background: '#fff', color: '#0284c7', fontWeight: 'bold', cursor: 'pointer' }}>로그인</button>
              <button disabled={checkingAuth} onClick={() => setAuthModal('signup')} style={{ padding: '8px 16px', borderRadius: '8px', border: 'none', background: '#0284c7', color: '#fff', fontWeight: 'bold', cursor: 'pointer' }}>회원가입</button>
            </div>
          )}
        </div>
      </header>
      {accountError && <p role="alert" style={{ textAlign: 'center', color: '#991b1b', padding: '8px' }}>{accountError}</p>}
      {(paymentReturn || paymentReturnNotice) && (
        <div className="portone-return-notice">
          <p role="status">{checkingPaymentReturn
            ? '테스트 결제 결과를 확인하고 있어요.'
            : paymentReturnNotice || (checkingAuth
              ? '로그인 상태를 확인하고 있어요.'
              : user ? '테스트 결제 결과를 확인하고 있어요.' : '로그인하면 테스트 결제 결과를 확인할 수 있어요.')}</p>
          {paymentReturn && paymentReturnNotice && user && !checkingPaymentReturn && (
            <button type="button" onClick={() => {
              setPaymentReturnNotice('');
              setPaymentReturnAttempt((value) => value + 1);
            }}>결제 결과 다시 확인</button>
          )}
        </div>
      )}

      {page === 'mypage' && user && (
        <MyPage user={user} bookings={bookings} loading={bookingsLoading} error={bookingsError} onCancel={cancelBooking} onBack={() => setPage('home')} />
      )}

      {page === 'admin' && isAdmin && (
        <AdminPage email={user.email} onBack={() => setPage('home')} onAccessLost={leaveAdmin} />
      )}

      {(page === 'home' || !user) && (
        <>
      {/* Search */}
      <section style={{ background: 'linear-gradient(135deg, #0284c7, #0369a1)', color: '#fff', padding: '40px 20px' }}>
        <div style={{ maxWidth: '1000px', margin: '0 auto' }}>
          <h1 style={{ fontSize: '32px', fontWeight: 900, marginBottom: '8px', textAlign: 'center' }}>항공권 최저가 검색</h1>
          <p style={{ textAlign: 'center', color: '#e0f2fe', marginBottom: '30px', fontSize: '18px' }}>
            구간과 날짜만 고르면 조회 시점의 실제 운임을 보여드려요.
          </p>

          <div style={{ background: '#fff', borderRadius: '20px', padding: '30px', color: '#0f172a', boxShadow: '0 10px 25px rgba(0,0,0,0.1)' }}>
            <fieldset style={{ border: 0, padding: 0, margin: '0 0 20px', display: 'flex', gap: '24px' }}>
              <legend style={{ marginBottom: '8px', fontWeight: 'bold' }}>여행 유형</legend>
              <label><input type="radio" name="trip" value="oneway" checked={params.trip === 'oneway'} onChange={() => setParams({ ...params, trip: 'oneway' })} /> 편도</label>
              <label><input type="radio" name="trip" value="round" checked={params.trip === 'round'} onChange={() => setParams({ ...params, trip: 'round' })} /> 왕복</label>
            </fieldset>
            <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(180px, 1fr))', gap: '16px' }}>
              <div>
                <label style={labelStyle} htmlFor="dep">출발지</label>
                <select id="dep" value={params.departure} onChange={(e) => setParams({ ...params, departure: e.target.value })} style={fieldStyle}>
                  {AIRPORTS.map((a) => <option key={a.id} value={a.id}>[{a.type}] {a.name}</option>)}
                </select>
              </div>
              <div>
                <label style={labelStyle} htmlFor="arr">도착지</label>
                <select id="arr" value={params.arrival} onChange={(e) => setParams({ ...params, arrival: e.target.value })} style={fieldStyle}>
                  {AIRPORTS.map((a) => <option key={a.id} value={a.id}>[{a.type}] {a.name}</option>)}
                </select>
              </div>
              <div>
                <label style={labelStyle} htmlFor="date">{params.trip === 'round' ? '가는 날' : '출발일'}</label>
                <input id="date" type="date" min={dateFromToday(0)} value={params.departureDate} onChange={(e) => setParams({ ...params, departureDate: e.target.value })} style={fieldStyle} />
              </div>
              {params.trip === 'round' && (
                <div>
                  <label style={labelStyle} htmlFor="return-date">오는 날</label>
                  <input id="return-date" type="date" min={params.departureDate || dateFromToday(0)} value={params.returnDate} onChange={(e) => setParams({ ...params, returnDate: e.target.value })} style={fieldStyle} />
                </div>
              )}
              <div>
                <label style={labelStyle} htmlFor="pax">인원</label>
                <select id="pax" value={params.passengers} onChange={(e) => setParams({ ...params, passengers: Number(e.target.value) })} style={fieldStyle}>
                  {[1, 2, 3, 4, 5, 6].map((n) => <option key={n} value={n}>성인 {n}명</option>)}
                </select>
              </div>
              <div>
                <label style={labelStyle} htmlFor="cabin">좌석 등급</label>
                <select id="cabin" value={params.cabin} onChange={(e) => setParams({ ...params, cabin: e.target.value })} style={fieldStyle}>
                  {CABINS.map((c) => <option key={c.id} value={c.id}>{c.label}</option>)}
                </select>
              </div>
            </div>
            <button
              onClick={handleSearch}
              disabled={isLoading}
              style={{ marginTop: '24px', width: '100%', background: isLoading ? '#94a3b8' : '#0284c7', color: '#fff', border: 'none', padding: '16px', borderRadius: '12px', fontSize: '20px', fontWeight: 900, cursor: isLoading ? 'wait' : 'pointer' }}
            >
              {isLoading ? '🔄 운임 조회 중...' : '🔍 항공권 검색'}
            </button>
          </div>
        </div>
      </section>

      <DestinationBanner onSelectDestination={selectDestination} />

      {/* Results */}
      {status !== 'idle' && (
        <section style={{ maxWidth: '1000px', margin: '40px auto', padding: '0 20px' }} aria-live="polite">
          {searched && (
            <div style={{ marginBottom: '20px', padding: '16px 20px', border: '1px solid #bae6fd', borderRadius: '12px', background: '#fff' }}>
              <h2 style={{ margin: '0 0 8px', fontSize: '20px' }}>{roundTrip ? (returning ? '오는 편 선택' : '가는 편 선택') : '편도 항공편'}</h2>
              <p style={{ margin: '4px 0', color: '#475569' }}>{returning ? searched.arr : searched.dep} → {returning ? searched.dep : searched.arr} · {returning ? searched.returnDate : searched.date} · 성인 {searched.passengers}명 · {CABINS.find((c) => c.id === searched.cabin)?.label}</p>
              {returning && outbound && (
                <>
                  <p style={{ color: '#0369a1' }}>선택한 가는 편 · {outbound.airline} {outbound.flightNums} · {outbound.date} {outbound.depTime} · {formatPrice(outbound.price, outbound.currency)}</p>
                  <button type="button" onClick={reselectOutbound} style={{ border: '1px solid #0284c7', color: '#0369a1', background: '#fff', borderRadius: '8px', padding: '8px 12px' }}>가는 편 다시 선택</button>
                </>
              )}
            </div>
          )}
          {isLoading && (
            <div style={{ textAlign: 'center', padding: '50px', fontSize: '20px', fontWeight: 'bold' }}>
              항공권을 찾고 있어요. 10초 정도 걸릴 수 있어요.
            </div>
          )}

          {status === 'error' && (
            <div role="alert" style={{ background: '#fef2f2', border: '1px solid #fecaca', color: '#991b1b', borderRadius: '14px', padding: '18px 24px', fontWeight: 'bold' }}>
              {errorMsg}
              {searchErrorStatus === 429 && <p>요청이 많아 잠시 제한됐어요. 잠시 후 다시 시도해 주세요.</p>}
              {searched && <button type="button" onClick={() => void loadFlights(searched, searchLeg)} style={{ display: 'block', marginTop: '12px', padding: '8px 12px' }}>같은 조건으로 다시 조회</button>}
            </div>
          )}

          {status === 'done' && results.length === 0 && (
            <div style={{ textAlign: 'center', padding: '50px', background: '#fff', borderRadius: '16px', border: '1px solid #e2e8f0' }}>
              <div style={{ fontSize: '20px', fontWeight: 900 }}>조건에 맞는 항공편이 없어요</div>
              <div style={{ color: '#64748b', marginTop: '8px' }}>날짜나 도착지를 바꿔서 다시 검색해 보세요. 일부 소형 공항은 운항 정보가 없을 수 있어요.</div>
              <button type="button" onClick={() => void loadFlights(searched, searchLeg)} style={{ marginTop: '12px', padding: '8px 12px' }}>같은 조건으로 다시 조회</button>
            </div>
          )}

          {status === 'done' && results.length > 0 && (
            <div>
              <div style={{ background: '#e0f2fe', border: '1px solid #bae6fd', borderRadius: '14px', padding: '18px 24px', marginBottom: '20px' }}>
                <div style={{ fontSize: '22px', fontWeight: 900, color: '#0c4a6e' }}>
                  {meta.dep} → {meta.arr} · 항공편 {visible.length}개{visible.length > 0 && <> · 최저 <span style={{ color: '#dc2626' }}>{formatPrice(lowest, currency)}</span></>}
                </div>
                <div style={{ fontSize: '13px', color: '#475569', marginTop: '6px' }}>
                  성인 {meta.passengers}명 기준 · 가격은 조회 시점 기준이며 변동될 수 있어요. 결제 전 판매처에서 최종 가격을 확인하세요.
                  {meta.observedAt && ` (조회: ${new Date(meta.observedAt).toLocaleString('ko-KR')}${meta.cached ? ', 저장된 결과' : ''})`}
                </div>
                <div style={{ fontSize: '13px', color: '#5b21b6', marginTop: '6px', fontWeight: 'bold' }}>
                  ※ "예약하기"는 연습용이에요. 실제 항공권 구매는 "판매처 링크 보기"를 이용하세요.
                </div>
              </div>

              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: '16px', flexWrap: 'wrap', gap: '12px' }}>
                <label style={{ display: 'flex', alignItems: 'center', gap: '8px', fontWeight: 'bold', cursor: 'pointer' }}>
                  <input type="checkbox" checked={directOnly} onChange={(e) => setDirectOnly(e.target.checked)} />
                  직항만 보기
                </label>
                <div style={{ display: 'flex', gap: '8px', flexWrap: 'wrap' }}>
                  {sortBtn('price', '최저가순')}
                  {sortBtn('time', '출발시간순')}
                  {sortBtn('duration', '소요시간순')}
                </div>
              </div>

              {visible.length === 0 && (
                <div style={{ textAlign: 'center', padding: '30px', color: '#64748b' }}>직항 항공편이 없어요. 필터를 해제해 보세요.</div>
              )}

              <div style={{ display: 'flex', flexDirection: 'column', gap: '16px' }}>
                {visible.map((f) => renderFlightCard(f, f.price === lowest))}
              </div>
            </div>
          )}
        </section>
      )}

        </>
      )}

      {seatFlight && (
        <SeatSelectModal
          key={seatFlight.flights.map((flight) => flight.offerId).join(',')}
          flights={seatFlight.flights}
          bookingLinks={booking}
          cabin={seatFlight.cabin}
          passengers={seatFlight.passengers}
          onBooked={addBooking}
          onRealLinks={showLinks}
          onSearchAgain={reselectOutbound}
          onViewBookings={() => {
            setSeatFlight(null);
            openBookings();
          }}
          onClose={(unfinishedPayment) => {
            setSeatFlight(null);
            if (unfinishedPayment) {
              setPaymentReturnNotice('');
              setPaymentReturn(unfinishedPayment);
            }
          }}
        />
      )}

      {/* 로그인 / 회원가입 */}
      {authModal && (
        <div style={{ position: 'fixed', inset: 0, background: 'rgba(0,0,0,0.5)', display: 'flex', justifyContent: 'center', alignItems: 'center', zIndex: 110, padding: '16px' }}>
          <div role="dialog" aria-modal="true" aria-labelledby="auth-title" style={{ background: '#fff', padding: '30px', borderRadius: '20px', width: '100%', maxWidth: '400px', position: 'relative' }}>
            <button type="button" onClick={closeAuth} aria-label="닫기" style={{ position: 'absolute', top: '16px', right: '16px', border: 'none', background: 'none', fontSize: '20px', cursor: 'pointer' }}>✕</button>

            {pendingAction && (
              <div style={{ background: '#eff6ff', border: '1px solid #bfdbfe', color: '#1e40af', borderRadius: '10px', padding: '10px 14px', marginBottom: '16px', fontSize: '13px', fontWeight: 'bold' }}>
                🔒 예약하려면 로그인이 필요해요. 로그인하면 바로 이어서 진행돼요.
              </div>
            )}

            <form onSubmit={handleAuth} noValidate>
              <h2 id="auth-title" style={{ fontSize: '24px', fontWeight: 900, marginBottom: '20px', textAlign: 'center' }}>
                {authModal === 'login' ? '로그인' : '회원가입'}
              </h2>

              {authModal === 'signup' && (
                <input type="text" placeholder="이름" autoComplete="name" value={signupForm.name} onChange={(e) => setSignupForm({ ...signupForm, name: e.target.value })} style={inputStyle} />
              )}
              <input
                type={authModal === 'login' ? 'text' : 'email'}
                placeholder={authModal === 'login' ? '이메일 또는 관리자 ID' : '이메일'}
                aria-label={authModal === 'login' ? '이메일 또는 관리자 ID' : '이메일'}
                autoComplete={authModal === 'login' ? 'username' : 'email'}
                autoCapitalize="none"
                value={authModal === 'login' ? loginForm.email : signupForm.email}
                onChange={(e) => (authModal === 'login' ? setLoginForm({ ...loginForm, email: e.target.value }) : setSignupForm({ ...signupForm, email: e.target.value }))}
                style={inputStyle}
              />
              <input
                type="password"
                placeholder="비밀번호"
                autoComplete={authModal === 'login' ? 'current-password' : 'new-password'}
                value={authModal === 'login' ? loginForm.password : signupForm.password}
                onChange={(e) => (authModal === 'login' ? setLoginForm({ ...loginForm, password: e.target.value }) : setSignupForm({ ...signupForm, password: e.target.value }))}
                style={{ ...inputStyle, marginBottom: '14px' }}
              />

              {authError && (
                <div role="alert" style={{ color: '#991b1b', fontSize: '13px', fontWeight: 'bold', marginBottom: '12px' }}>{authError}</div>
              )}

              <button type="submit" disabled={authBusy} style={{ width: '100%', background: '#0284c7', color: '#fff', padding: '14px', borderRadius: '8px', border: 'none', fontWeight: 900, cursor: 'pointer' }}>
                {authBusy ? '처리 중…' : authModal === 'login' ? '로그인' : '가입하고 시작하기'}
              </button>
            </form>

            <div style={{ textAlign: 'center', marginTop: '14px', fontSize: '14px', color: '#475569' }}>
              {authModal === 'login' ? '계정이 없으신가요? ' : '이미 계정이 있으신가요? '}
              <button type="button" onClick={() => switchAuth(authModal === 'login' ? 'signup' : 'login')} style={{ border: 'none', background: 'none', color: '#0284c7', fontWeight: 'bold', cursor: 'pointer', padding: 0 }}>
                {authModal === 'login' ? '회원가입' : '로그인'}
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
