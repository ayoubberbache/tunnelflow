import { memo, useMemo } from 'react';
import type { TrafficEntry, TunnelStatus } from '../types/traffic';

interface StatsBarProps {
  entries: TrafficEntry[];
  status: TunnelStatus | null;
}

function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

export const StatsBar = memo(function StatsBar({ entries, status }: StatsBarProps) {
  const stats = useMemo(() => {
    const total = entries.length;
    if (total === 0) {
      return {
        total: 0,
        successRate: '—',
        avgMs: '—',
        p95Ms: '—',
        errors: 0,
      };
    }

    let okCount = 0;
    let errCount = 0;
    let sumMs = 0;
    const durations: number[] = [];

    for (let i = 0; i < total; i++) {
      const e = entries[i];
      if (e.statusCode >= 200 && e.statusCode < 400) okCount++;
      if (e.statusCode >= 400 || e.statusCode === 0) errCount++;
      sumMs += e.durationMs;
      durations.push(e.durationMs);
    }

    durations.sort((a, b) => a - b);
    const p95Idx = Math.min(total - 1, Math.floor(total * 0.95));

    return {
      total,
      successRate: `${Math.round((okCount / total) * 100)}%`,
      avgMs: `${(sumMs / total).toFixed(1)} ms`,
      p95Ms: `${durations[p95Idx].toFixed(1)} ms`,
      errors: errCount,
    };
  }, [entries]);

  return (
    <section className="grid grid-cols-2 gap-3 sm:grid-cols-4">
      <StatCard
        label="Total Requests"
        value={String(stats.total)}
        sub={stats.errors > 0 ? `${stats.errors} errors` : `${stats.successRate} healthy`}
        accent={stats.errors > 0 ? 'amber' : 'emerald'}
      />
      <StatCard
        label="Avg / p95 Latency"
        value={stats.avgMs}
        sub={`p95 ${stats.p95Ms}`}
        accent="neutral"
      />
      <StatCard
        label="Tunnel RTT"
        value={status ? `${status.rttMs.toFixed(1)} ms` : '—'}
        sub={`${status?.activeStreams ?? 0} active streams`}
        accent={status?.connected ? 'emerald' : 'amber'}
      />
      <StatCard
        label="Bandwidth (In / Out)"
        value={status ? formatBytes(status.bytesIn + status.bytesOut) : '0 B'}
        sub={status ? `${formatBytes(status.bytesIn)} in · ${formatBytes(status.bytesOut)} out` : 'Waiting for data'}
        accent="neutral"
      />
    </section>
  );
});

function StatCard({
  label,
  value,
  sub,
  accent,
}: {
  label: string;
  value: string;
  sub: string;
  accent: 'emerald' | 'amber' | 'neutral';
}) {
  const dotColor =
    accent === 'emerald'
      ? 'bg-[#0070F3]'
      : accent === 'amber'
        ? 'bg-[#F5A623]'
        : 'bg-[#525252]';

  return (
    <div className="rounded-lg border border-[#222222] bg-[#0A0A0A] px-4 py-3 transition-colors hover:border-[#333333]">
      <div className="flex items-center justify-between">
        <span className="text-[12px] font-medium text-[#888888]">{label}</span>
        <span className={`h-1.5 w-1.5 rounded-full ${dotColor}`} />
      </div>
      <div className="mt-1.5 font-mono text-[20px] font-semibold tracking-tight text-[#EDEDED]">
        {value}
      </div>
      <div className="mt-0.5 font-mono text-[11px] text-[#666666]">{sub}</div>
    </div>
  );
}
