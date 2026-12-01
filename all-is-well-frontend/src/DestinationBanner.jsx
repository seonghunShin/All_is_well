import { useRef } from 'react';

const RECOMMEND_DESTINATIONS = [
  {
    id: 'CJU',
    name: '제주',
    country: '대한민국',
    tag: '가까운 곳에서 쉬어가기',
    desc: '푸른 바다와 느긋한 하루',
    img: 'https://images.unsplash.com/photo-1540959733332-eab4deabeeaf?auto=format&fit=crop&w=600&q=80',
  },
  {
    id: 'NRT',
    name: '도쿄',
    country: '일본',
    tag: '도시의 화려한 야경',
    desc: '익숙함과 새로움 사이',
    img: 'https://images.unsplash.com/photo-1503899036084-c55cdd92da26?auto=format&fit=crop&w=600&q=80',
  },
  {
    id: 'DAD',
    name: '다낭',
    country: '베트남',
    tag: '따뜻한 휴식이 필요할 때',
    desc: '햇살을 따라 떠나는 여행',
    img: 'https://images.unsplash.com/photo-1559592413-7cec4d0cae2b?auto=format&fit=crop&w=600&q=80',
  },
  {
    id: 'BKK',
    name: '방콕',
    country: '태국',
    tag: '미식과 화려한 야시장',
    desc: '감각이 살아나는 휴양',
    img: 'https://images.unsplash.com/photo-1508009603885-50cf7c579365?auto=format&fit=crop&w=600&q=80',
  },
  {
    id: 'DPS',
    name: '발리',
    country: '인도네시아',
    tag: '에메랄드빛 힐링',
    desc: '신비로운 자연 속 에코 여행',
    img: 'https://images.unsplash.com/photo-1537996194471-e657df975ab4?auto=format&fit=crop&w=600&q=80',
  },
  {
    id: 'CDG',
    name: '파리',
    country: '프랑스',
    tag: '낭만이 가득한 도심',
    desc: '예술과 문화가 숨쉬는 거리',
    img: 'https://images.unsplash.com/photo-1502602898657-3e91760cbb34?auto=format&fit=crop&w=600&q=80',
  },
];

export default function DestinationBanner({ onSelectDestination }) {
  const scrollRef = useRef(null);

  const handleScroll = (direction) => {
    if (scrollRef.current) {
      const scrollAmount = direction === 'left' ? -320 : 320;
      scrollRef.current.scrollBy({ left: scrollAmount, behavior: 'smooth' });
    }
  };

  return (
    <section aria-labelledby="recommend-destinations" style={{ maxWidth: '1000px', margin: '40px auto 0', padding: '0 20px' }}>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-end', marginBottom: '16px' }}>
        <div>
          <span style={{ fontSize: '12px', fontWeight: 'bold', color: '#0284c7', letterSpacing: '1px' }}>
            FIND YOUR NEXT DESTINATION
          </span>
          <h2 id="recommend-destinations" style={{ fontSize: '24px', fontWeight: 900, margin: '4px 0 0', color: '#0f172a' }}>
            다음 여행, 어디가 좋을까요?
          </h2>
          <p style={{ color: '#64748b', fontSize: '14px', margin: '4px 0 0' }}>
            가볍게 떠나기 좋은 여행지부터 살펴보세요.
          </p>
        </div>

        <div style={{ display: 'flex', gap: '8px' }}>
          <button
            type="button"
            onClick={() => handleScroll('left')}
            aria-label="이전 여행지"
            style={{
              width: '36px',
              height: '36px',
              borderRadius: '50%',
              border: '1px solid #cbd5e1',
              background: '#fff',
              cursor: 'pointer',
              fontWeight: 'bold',
              fontSize: '16px',
              color: '#475569',
            }}
          >
            ‹
          </button>
          <button
            type="button"
            onClick={() => handleScroll('right')}
            aria-label="다음 여행지"
            style={{
              width: '36px',
              height: '36px',
              borderRadius: '50%',
              border: '1px solid #cbd5e1',
              background: '#fff',
              cursor: 'pointer',
              fontWeight: 'bold',
              fontSize: '16px',
              color: '#475569',
            }}
          >
            ›
          </button>
        </div>
      </div>

      <div
        ref={scrollRef}
        className="hide-scrollbar"
        style={{
          display: 'flex',
          gap: '20px',
          overflowX: 'auto',
          scrollSnapType: 'x mandatory',
          paddingBottom: '16px',
          scrollBehavior: 'smooth',
        }}
      >
        {RECOMMEND_DESTINATIONS.map((item) => (
          <button
            type="button"
            key={item.id}
            aria-label={`도착지 선택 ${item.name}`}
            onClick={() => onSelectDestination(item.id)}
            style={{
              flex: '0 0 min(300px, 82vw)',
              textAlign: 'left',
              padding: 0,
              scrollSnapAlign: 'start',
              background: '#fff',
              borderRadius: '20px',
              overflow: 'hidden',
              border: '1px solid #e2e8f0',
              cursor: 'pointer',
              boxShadow: '0 4px 15px rgba(0,0,0,0.05)',
              transition: 'transform 0.2s ease, box-shadow 0.2s ease',
            }}
            onMouseEnter={(e) => {
              e.currentTarget.style.transform = 'translateY(-4px)';
              e.currentTarget.style.boxShadow = '0 10px 20px rgba(0,0,0,0.1)';
            }}
            onMouseLeave={(e) => {
              e.currentTarget.style.transform = 'translateY(0)';
              e.currentTarget.style.boxShadow = '0 4px 15px rgba(0,0,0,0.05)';
            }}
          >
            <span style={{ position: 'relative', display: 'block', height: '180px', width: '100%' }}>
              <img
                src={item.img}
                alt=""
                loading="lazy"
                decoding="async"
                style={{ width: '100%', height: '100%', objectFit: 'cover' }}
              />
              <span
                style={{
                  position: 'absolute',
                  top: '12px',
                  left: '12px',
                  background: 'rgba(255, 255, 255, 0.9)',
                  backdropFilter: 'blur(4px)',
                  color: '#0f172a',
                  fontSize: '11px',
                  fontWeight: 'bold',
                  padding: '4px 10px',
                  borderRadius: '20px',
                }}
              >
                {item.tag}
              </span>
              <span
                aria-hidden="true"
                style={{
                  position: 'absolute',
                  bottom: '12px',
                  right: '12px',
                  width: '32px',
                  height: '32px',
                  borderRadius: '50%',
                  background: '#fff',
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'center',
                  fontWeight: 'bold',
                  fontSize: '14px',
                  boxShadow: '0 2px 6px rgba(0,0,0,0.15)',
                }}
              >
                ↗
              </span>
            </span>
            <span style={{ display: 'block', padding: '16px 20px', width: '100%', boxSizing: 'border-box' }}>
              <span style={{ display: 'flex', alignItems: 'baseline', gap: '6px' }}>
                <span style={{ fontSize: '20px', fontWeight: 900, color: '#0f172a' }}>{item.name}</span>
                <span style={{ fontSize: '13px', color: '#64748b' }}>{item.country}</span>
              </span>
              <span style={{ display: 'block', color: '#475569', fontSize: '13px', margin: '6px 0 0' }}>{item.desc}</span>
            </span>
          </button>
        ))}
      </div>
    </section>
  );
}
