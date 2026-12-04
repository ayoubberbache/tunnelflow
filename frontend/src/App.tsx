import { lazy, Suspense, useCallback, useDeferredValue, useEffect, useMemo, useState, useTransition } from 'react';
import { RequestDetail } from './components/RequestDetail';
import { RequestList, type MethodFilter } from './components/RequestList';
import { StatsBar } from './components/StatsBar';
import { TopBar } from './components/TopBar';
import type { TrafficEntry, TunnelStatus } from './types/traffic';

const ReplayModal = lazy(() => import('./components/ReplayModal'));

export function App() {
  const [entries, setEntries] = useState<TrafficEntry[]>([]);
  const [status, setStatus] = useState<TunnelStatus | null>(null);
  const [wsConnected, setWsConnected] = useState(false);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [searchQuery, setSearchQuery] = useState('');
  const [methodFilter, setMethodFilter] = useState<MethodFilter>('ALL');
  const [replayTarget, setReplayTarget] = useState<TrafficEntry | null>(null);
  const [isSendingTest, startTestTransition] = useTransition();

  const deferredSearch = useDeferredValue(searchQuery);

  useEffect(() => {
    let ws: WebSocket | null = null;
    let reconnectTimer: number | undefined;
    let disposed = false;

    Promise.all([
      fetch('/api/status').then((r) => (r.ok ? r.json() : null)).catch(() => null),
      fetch('/api/requests').then((r) => (r.ok ? r.json() : null)).catch(() => null),
    ]).then(([initialStatus, initialRequests]) => {
      if (disposed) return;
      if (initialStatus) setStatus(initialStatus);
      if (Array.isArray(initialRequests) && initialRequests.length > 0) {
        const reversed = (initialRequests as TrafficEntry[]).slice().reverse();
        setEntries(reversed);
        setSelectedId((prev) => prev ?? reversed[0].id);
      }
    });

    function connectWs() {
      if (disposed) return;
      const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
      ws = new WebSocket(`${proto}//${window.location.host}/ws`);

      ws.onopen = () => setWsConnected(true);
      ws.onclose = () => {
        setWsConnected(false);
        if (!disposed) {
          reconnectTimer = window.setTimeout(connectWs, 1500);
        }
      };
      ws.onmessage = (ev) => {
        try {
          const msg = JSON.parse(ev.data);
          if (msg.type === 'tunnel_status') {
            setStatus(msg.status);
          } else if (msg.type === 'traffic_snapshot') {
            const list = (msg.entries as TrafficEntry[]).slice().reverse();
            setEntries(list);
            if (list.length > 0) {
              setSelectedId((prev) => prev ?? list[0].id);
            }
          } else if (msg.type === 'traffic_event') {
            const entry = msg.entry as TrafficEntry;
            setEntries((prev) => [entry, ...prev.filter((e) => e.id !== entry.id)].slice(0, 500));
            setSelectedId((prev) => prev ?? entry.id);
          } else if (msg.type === 'traffic_cleared') {
            setEntries([]);
            setSelectedId(null);
          }
        } catch {
          // ignore malformed frames
        }
      };
    }

    connectWs();
    return () => {
      disposed = true;
      if (reconnectTimer) clearTimeout(reconnectTimer);
      ws?.close();
    };
  }, []);

  const filteredEntries = useMemo(() => {
    const q = deferredSearch.trim().toLowerCase();
    return entries.filter((e) => {
      if (methodFilter === 'GET' && e.method !== 'GET') return false;
      if (methodFilter === 'POST' && e.method !== 'POST') return false;
      if (methodFilter === 'ERR' && e.statusCode < 400) return false;
      if (!q) return true;
      return (
        e.method.toLowerCase().includes(q) ||
        e.path.toLowerCase().includes(q) ||
        String(e.statusCode).includes(q)
      );
    });
  }, [entries, deferredSearch, methodFilter]);

  const selectedEntry = useMemo(
    () => entries.find((e) => e.id === selectedId) ?? null,
    [entries, selectedId]
  );

  const handleClear = useCallback(async () => {
    await fetch('/api/clear', { method: 'POST' });
  }, []);

  const handleSendTest = useCallback(() => {
    startTestTransition(async () => {
      try {
        const res = await fetch('/api/replay', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({
            method: 'GET',
            path: '/health',
            headers: { 'X-Source': 'TunnelFlow-Dashboard' },
            body: '',
          }),
        });
        if (res.ok) {
          const created: TrafficEntry = await res.json();
          setEntries((prev) => [created, ...prev.filter((e) => e.id !== created.id)].slice(0, 500));
          setSelectedId(created.id);
        }
      } catch {
        // ignore
      }
    });
  }, []);

  const handleReplayed = useCallback((newEntry: TrafficEntry) => {
    setEntries((prev) => [newEntry, ...prev.filter((e) => e.id !== newEntry.id)].slice(0, 500));
    setSelectedId(newEntry.id);
  }, []);

  const handleCloseReplay = useCallback(() => setReplayTarget(null), []);

  return (
    <div className="flex h-screen w-screen flex-col overflow-hidden bg-[#000000]">
      <TopBar
        status={status}
        wsConnected={wsConnected}
        requestCount={entries.length}
        onClear={handleClear}
        onSendTest={handleSendTest}
        testing={isSendingTest}
      />

      <div className="flex min-h-0 flex-1 flex-col gap-3 p-4 sm:p-5">
        <StatsBar entries={entries} status={status} />

        <main className="grid min-h-0 flex-1 grid-cols-1 overflow-hidden rounded-lg border border-[#222222] bg-[#0A0A0A] lg:grid-cols-[360px_1fr]">
          <RequestList
            entries={filteredEntries}
            selectedId={selectedId}
            searchQuery={searchQuery}
            methodFilter={methodFilter}
            publicUrl={status?.publicUrl}
            onSearchChange={setSearchQuery}
            onMethodFilterChange={setMethodFilter}
            onSelect={setSelectedId}
          />
          <RequestDetail
            entry={selectedEntry}
            onOpenReplay={setReplayTarget}
          />
        </main>
      </div>

      {replayTarget ? (
        <Suspense fallback={null}>
          <ReplayModal
            entry={replayTarget}
            onClose={handleCloseReplay}
            onReplayed={handleReplayed}
          />
        </Suspense>
      ) : null}
    </div>
  );
}

export default App;
