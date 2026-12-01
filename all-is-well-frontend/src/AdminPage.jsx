import { useEffect, useRef, useState } from 'react';
import { requestJson } from './api.js';
import './admin.css';

const PAGE_SIZE = 20;
const DATE_FORMAT = new Intl.DateTimeFormat('ko-KR', { dateStyle: 'short', timeStyle: 'short' });
const thStyle = { textAlign: 'left', padding: '12px 14px', fontSize: '13px', color: '#64748b', fontWeight: 700, whiteSpace: 'nowrap', borderBottom: '1px solid #e2e8f0' };
const tdStyle = { padding: '12px 14px', fontSize: '14px', borderBottom: '1px solid #f1f5f9', whiteSpace: 'nowrap' };
const smallBtn = (color, filled = false) => ({
  padding: '6px 10px',
  borderRadius: '6px',
  border: `1px solid ${color}`,
  background: filled ? color : '#fff',
  color: filled ? '#fff' : color,
  fontSize: '12px',
  fontWeight: 'bold',
  cursor: 'pointer',
});

function Badge({ children, bg, color }) {
  return (
    <span style={{ background: bg, color, padding: '3px 8px', borderRadius: '999px', fontSize: '12px', fontWeight: 700 }}>
      {children}
    </span>
  );
}

function formatDate(value) {
  return value ? DATE_FORMAT.format(new Date(value)) : '—';
}

function isAccessLost(error) {
  return error.status === 401 || (error.status === 403 && error.code !== 'ORIGIN_MISMATCH');
}

export default function AdminPage({ email, onBack, onAccessLost }) {
  const [input, setInput] = useState('');
  const [{ query, page }, setFilter] = useState({ query: '', page: 1 });
  const [response, setResponse] = useState(null);
  const [reload, setReload] = useState(0);
  const [actionError, setActionError] = useState('');
  const [busy, setBusy] = useState(false);
  const [confirmId, setConfirmId] = useState(null);
  const actionRequest = useRef(null);
  const requestKey = JSON.stringify([query, page, reload]);
  const loading = response?.key !== requestKey;
  const loadError = loading ? '' : response.error;
  const list = response?.list;

  useEffect(() => () => actionRequest.current?.abort(), []);

  useEffect(() => {
    const nextQuery = input.trim();
    if (busy || nextQuery === query) return undefined;
    const timer = window.setTimeout(() => {
      setConfirmId(null);
      setActionError('');
      setFilter({ query: nextQuery, page: 1 });
    }, 300);
    return () => window.clearTimeout(timer);
  }, [input, query, busy]);

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    const params = new URLSearchParams({ q: query, page: String(page), pageSize: String(PAGE_SIZE) });
    Promise.all([
      requestJson(`/api/admin/users?${params}`, { signal }),
      requestJson('/api/admin/stats', { signal }),
    ])
      .then(([list, stats]) => {
        if (!signal.aborted) setResponse({ key: requestKey, list, stats, error: '' });
      })
      .catch((error) => {
        if (signal.aborted) return;
        if (isAccessLost(error)) onAccessLost();
        else setResponse({ key: requestKey, error: error.message });
      });
    return () => controller.abort();
  }, [page, query, requestKey, onAccessLost]);

  const search = (event) => {
    event.preventDefault();
    if (actionRequest.current) return;
    const nextQuery = input.trim();
    if (nextQuery === query && page === 1) return;
    setConfirmId(null);
    setActionError('');
    setFilter({ query: nextQuery, page: 1 });
  };

  const changePage = (newPage) => {
    setConfirmId(null);
    setActionError('');
    setFilter({ query, page: newPage });
  };

  const updateUser = async (user, method, body) => {
    if (actionRequest.current) return;
    const controller = new AbortController();
    actionRequest.current = controller;
    const { signal } = controller;
    setBusy(true);
    setActionError('');
    try {
      await requestJson(`/api/admin/users/${encodeURIComponent(user.id)}`, { method, body, signal });
      if (signal.aborted) return;
      if (method === 'DELETE' && page > 1 && list?.users.length === 1) {
        changePage(page - 1);
      } else {
        setReload((value) => value + 1);
      }
    } catch (error) {
      if (signal.aborted) return;
      if (isAccessLost(error)) onAccessLost();
      else setActionError(error.message);
    } finally {
      actionRequest.current = null;
      if (!signal.aborted) {
        setBusy(false);
        setConfirmId(null);
      }
    }
  };

  const totalPages = Math.max(1, Math.ceil((list?.total ?? 0) / PAGE_SIZE));
  const actionDisabled = loading || busy;

  const { users = [], total = 0 } = list ?? {};
  const stats = response?.stats;
  const error = actionError || loadError;

  const statCard = (label, value, color = '#0f172a') => (
    <div style={{ flex: '1 1 140px', background: '#fff', border: '1px solid #e2e8f0', borderRadius: '14px', padding: '16px 18px' }}>
      <div style={{ fontSize: '13px', color: '#64748b' }}>{label}</div>
      <div style={{ fontSize: '26px', fontWeight: 900, color }}>{stats ? value : '–'}</div>
    </div>
  );

  return (
    <main className="member-admin" style={{ maxWidth: '1100px', margin: '40px auto 80px', padding: '0 20px' }}>
      <button type="button" onClick={onBack} style={{ border: 'none', background: 'none', color: '#0284c7', fontWeight: 'bold', cursor: 'pointer', padding: 0, marginBottom: '16px', fontSize: '15px' }}>
        ← 항공권 검색으로 돌아가기
      </button>

      <h1 style={{ fontSize: '24px', fontWeight: 900, margin: '0 0 16px' }}>🛠 회원 관리</h1>

      <div style={{ display: 'flex', gap: '12px', flexWrap: 'wrap', marginBottom: '20px' }}>
        {statCard('전체 회원', stats?.total)}
        {statCard('최근 7일 가입', stats?.newLast7d, '#0284c7')}
        {statCard('관리자', stats?.admins, '#7c3aed')}
        {statCard('정지된 회원', stats?.suspended, '#dc2626')}
      </div>

      <div style={{ background: '#fff', border: '1px solid #e2e8f0', borderRadius: '16px', overflow: 'hidden' }}>
        <div style={{ padding: '14px', borderBottom: '1px solid #e2e8f0', display: 'flex', gap: '10px', alignItems: 'center', flexWrap: 'wrap' }}>
          <input
            type="search"
            aria-label="회원 검색"
            placeholder="이름 또는 이메일로 검색"
            value={input}
            onKeyDown={(event) => { if (event.key === 'Enter') search(event); }}
            onChange={(e) => setInput(e.target.value)}
            style={{ flex: 1, minWidth: '200px', padding: '10px 12px', borderRadius: '8px', border: '1px solid #cbd5e1', fontSize: '14px' }}
          />
          <span style={{ fontSize: '13px', color: '#64748b' }}>{total}명</span>
        </div>

        {error && (
          <div role="alert" style={{ padding: '12px 16px', background: '#fef2f2', color: '#991b1b', fontSize: '14px', fontWeight: 'bold' }}>
            {error}{loadError && <button type="button" onClick={() => setReload((value) => value + 1)} style={{ ...smallBtn('#991b1b'), marginLeft: 8 }}>다시 시도</button>}
          </div>
        )}

        <div style={{ overflowX: 'auto' }}>
          <table aria-busy={loading} style={{ width: '100%', borderCollapse: 'collapse' }}>
            <thead>
              <tr style={{ background: '#f8fafc' }}>
                {['ID', '이름', '이메일/ID', '권한', '상태', '가입일', '마지막 로그인', '관리'].map((h) => (
                  <th key={h} scope="col" style={thStyle}>{h}</th>
                ))}
              </tr>
            </thead>
            <tbody style={{ opacity: loading ? 0.5 : 1 }}>
              {loading && <tr><td colSpan={8} style={{ ...tdStyle, textAlign: 'center' }} role="status">회원 정보를 불러오는 중이에요.</td></tr>}
              {!loading && !loadError && users.map((u) => {
                const isMe = u.email === email;
                return (
                  <tr key={u.id}>
                    <td style={tdStyle}>{u.id}</td>
                    <td style={{ ...tdStyle, fontWeight: 600 }}>{u.name}{isMe && <span style={{ color: '#0284c7', fontSize: '12px' }}> (나)</span>}</td>
                    <td style={tdStyle}>{u.email}</td>
                    <td style={tdStyle}>
                      {u.role === 'admin' ? <Badge bg="#ede9fe" color="#6d28d9">관리자</Badge> : <Badge bg="#f1f5f9" color="#475569">일반</Badge>}
                    </td>
                    <td style={tdStyle}>
                      {u.status === 'active' ? <Badge bg="#dcfce7" color="#166534">정상</Badge> : <Badge bg="#fee2e2" color="#991b1b">정지</Badge>}
                    </td>
                    <td style={tdStyle}>{formatDate(u.createdAt)}</td>
                    <td style={tdStyle}>{formatDate(u.lastLoginAt)}</td>
                    <td style={tdStyle}>
                      {isMe || u.managedAdmin ? (
                        <span style={{ color: '#64748b', fontSize: '12px' }}>{isMe ? '본인 계정' : '기본 관리자'}</span>
                      ) : confirmId === u.id ? (
                        <span style={{ display: 'inline-flex', gap: '6px', alignItems: 'center' }}>
                          <span style={{ fontSize: '12px', color: '#991b1b', fontWeight: 'bold' }}>정말 삭제할까요?</span>
                          <button type="button" disabled={actionDisabled} onClick={() => updateUser(u, 'DELETE')} style={smallBtn('#dc2626', true)}>삭제</button>
                          <button type="button" onClick={() => setConfirmId(null)} style={smallBtn('#64748b')}>취소</button>
                        </span>
                      ) : (
                        <span style={{ display: 'inline-flex', gap: '6px' }}>
                          <button type="button" disabled={actionDisabled} onClick={() => updateUser(u, 'PATCH', { role: u.role === 'admin' ? 'user' : 'admin' })} style={smallBtn('#7c3aed')}>
                            {u.role === 'admin' ? '관리자 해제' : '관리자 지정'}
                          </button>
                          <button type="button" disabled={actionDisabled} onClick={() => updateUser(u, 'PATCH', { status: u.status === 'active' ? 'suspended' : 'active' })} style={smallBtn(u.status === 'active' ? '#d97706' : '#16a34a')}>
                            {u.status === 'active' ? '정지' : '정지 해제'}
                          </button>
                          <button type="button" disabled={actionDisabled} onClick={() => setConfirmId(u.id)} style={smallBtn('#dc2626')}>삭제</button>
                        </span>
                      )}
                    </td>
                  </tr>
                );
              })}
              {!loading && !loadError && users.length === 0 && (
                <tr>
                  <td colSpan={8} style={{ ...tdStyle, textAlign: 'center', color: '#94a3b8', padding: '40px' }}>
                    {query ? '검색 결과가 없어요.' : '아직 가입한 회원이 없어요.'}
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>

        <div style={{ padding: '12px', display: 'flex', justifyContent: 'center', alignItems: 'center', gap: '12px' }}>
          <button type="button" disabled={actionDisabled || page <= 1} onClick={() => changePage(page - 1)} style={{ ...smallBtn('#64748b'), opacity: page <= 1 ? 0.4 : 1 }}>이전</button>
          <span style={{ fontSize: '13px', color: '#475569' }}>{page} / {totalPages}</span>
          <button type="button" disabled={actionDisabled || page >= totalPages} onClick={() => changePage(page + 1)} style={{ ...smallBtn('#64748b'), opacity: page >= totalPages ? 0.4 : 1 }}>다음</button>
        </div>
      </div>
    </main>
  );
}
