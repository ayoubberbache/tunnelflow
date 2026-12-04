import { Check, Copy, Search } from 'lucide-react';
import { memo, useState } from 'react';
import type { TrafficEntry } from '../types/traffic';

export type MethodFilter = 'ALL' | 'GET' | 'POST' | 'ERR';

interface RequestListProps {
  entries: TrafficEntry[];
  selectedId: string | null;
  searchQuery: string;
  methodFilter: MethodFilter;
  publicUrl?: string;
  onSearchChange: (q: string) => void;
  onMethodFilterChange: (f: MethodFilter) => void;
  onSelect: (id: string) => void;
}

const METHOD_BADGE: Record<string, string> = {
  GET: 'text-[#3291FF] bg-[#0A192F] border-[#1E3A5F]',
  POST: 'text-[#45D483] bg-[#0B1F15] border-[#1B3B2B]',
  PUT: 'text-[#F5A623] bg-[#1E160A] border-[#3D2C14]',
  PATCH: 'text-[#A78BFA] bg-[#19142B] border-[#302454]',
  DELETE: 'text-[#F87171] bg-[#210D13] border-[#3B1B24]',
};

function statusBadge(code: number): string {
  if (code >= 500) return 'text-[#F87171]';
  if (code >= 400) return 'text-[#F5A623]';
  if (code >= 300) return 'text-[#3291FF]';
  if (code >= 200) return 'text-[#45D483]';
  return 'text-[#888888]';
}

const RequestRow = memo(function RequestRow({
  entry,
  isSelected,
  onSelect,
}: {
  entry: TrafficEntry;
  isSelected: boolean;
  onSelect: (id: string) => void;
}) {
  const mClass = METHOD_BADGE[entry.method] || 'text-[#A1A1AA] bg-[#141414] border-[#262626]';

  return (
    <button
      onClick={() => onSelect(entry.id)}
      className={`group relative flex w-full flex-col gap-1.5 border-b border-[#1A1A1A] px-3.5 py-3 text-left transition-colors cursor-pointer [content-visibility:auto] [contain-intrinsic-size:64px] ${
        isSelected ? 'bg-[#141414]' : 'bg-transparent hover:bg-[#0D0D0D]'
      }`}
    >
      {isSelected ? (
        <span className="absolute inset-y-0 left-0 w-[2px] bg-white" />
      ) : null}

      <div className="flex items-center justify-between gap-2">
        <div className="flex min-w-0 items-center gap-2">
          <span
            className={`shrink-0 rounded border px-1.5 py-0.5 font-mono text-[10px] font-semibold ${mClass}`}
          >
            {entry.method}
          </span>
          <span className="truncate font-mono text-[12px] text-[#EDEDED] group-hover:text-white">
            {entry.path}
          </span>
        </div>
        <span className={`shrink-0 font-mono text-[11px] font-semibold ${statusBadge(entry.statusCode)}`}>
          {entry.statusCode || '—'}
        </span>
      </div>

      <div className="flex items-center justify-between text-[11px] text-[#666666]">
        <div className="flex items-center gap-2 font-mono">
          <span>{entry.durationMs.toFixed(1)} ms</span>
          <span>·</span>
          <span>stream #{entry.streamId}</span>
          {entry.replayed ? (
            <span className="rounded border border-[#2E234D] bg-[#151024] px-1.5 py-0 text-[10px] font-medium text-[#A78BFA]">
              Replayed
            </span>
          ) : null}
        </div>
        <span className="font-mono text-[10px]">
          {new Date(entry.timestamp).toLocaleTimeString([], { hour12: false })}
        </span>
      </div>
    </button>
  );
});

const FILTERS: MethodFilter[] = ['ALL', 'GET', 'POST', 'ERR'];

export const RequestList = memo(function RequestList({
  entries,
  selectedId,
  searchQuery,
  methodFilter,
  publicUrl,
  onSearchChange,
  onMethodFilterChange,
  onSelect,
}: RequestListProps) {
  const [copiedCurl, setCopiedCurl] = useState(false);
  const sampleCurl = `curl -H "X-Tunnel-Subdomain: api-demo" ${publicUrl || 'http://127.0.0.1:8080'}/health`;

  function copyCurl() {
    navigator.clipboard?.writeText(sampleCurl).catch(() => {});
    setCopiedCurl(true);
    window.setTimeout(() => setCopiedCurl(false), 1500);
  }

  return (
    <aside className="flex h-full min-h-0 flex-col border-r border-[#222222] bg-[#0A0A0A]">
      <div className="border-b border-[#222222] p-3 space-y-2.5">
        <div className="relative">
          <Search className="pointer-events-none absolute left-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-[#666666]" />
          <input
            type="text"
            value={searchQuery}
            onChange={(e) => onSearchChange(e.target.value)}
            placeholder="Filter by path, method, or status..."
            className="w-full rounded-md border border-[#222222] bg-[#000000] py-1.5 pl-8 pr-2.5 text-[12px] text-[#EDEDED] placeholder:text-[#525252] focus:border-[#525252] focus:outline-none"
          />
        </div>

        <div className="flex items-center justify-between">
          <div className="flex items-center gap-1">
            {FILTERS.map((f) => {
              const active = methodFilter === f;
              return (
                <button
                  key={f}
                  onClick={() => onMethodFilterChange(f)}
                  className={`rounded-md px-2.5 py-1 text-[11px] font-medium transition-colors cursor-pointer ${
                    active
                      ? 'bg-[#1A1A1A] text-white border border-[#333333]'
                      : 'text-[#888888] border border-transparent hover:text-[#EDEDED]'
                  }`}
                >
                  {f}
                </button>
              );
            })}
          </div>
          <span className="font-mono text-[11px] text-[#666666]">{entries.length} reqs</span>
        </div>
      </div>

      <div className="flex-1 overflow-y-auto">
        {entries.length === 0 ? (
          <div className="flex h-full flex-col items-center justify-center px-5 text-center">
            <p className="text-[13px] font-medium text-[#EDEDED]">Waiting for requests</p>
            <p className="mt-1 text-[12px] text-[#737373]">
              Click <strong className="text-[#EDEDED] font-medium">Send Test Request</strong> above or run:
            </p>
            <div className="mt-3 flex w-full items-center justify-between gap-2 rounded-md border border-[#222222] bg-[#000000] px-2.5 py-2 text-left">
              <code className="truncate font-mono text-[11px] text-[#A1A1AA]">{sampleCurl}</code>
              <button
                onClick={copyCurl}
                className="shrink-0 rounded p-1 text-[#666666] hover:text-white cursor-pointer"
                title="Copy curl command"
              >
                {copiedCurl ? <Check className="h-3.5 w-3.5 text-[#45D483]" /> : <Copy className="h-3.5 w-3.5" />}
              </button>
            </div>
          </div>
        ) : (
          entries.map((entry) => (
            <RequestRow
              key={entry.id}
              entry={entry}
              isSelected={entry.id === selectedId}
              onSelect={onSelect}
            />
          ))
        )}
      </div>
    </aside>
  );
});
