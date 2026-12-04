import { motion } from 'framer-motion';
import { Check, Copy, Play } from 'lucide-react';
import { memo, useState } from 'react';
import type { TrafficEntry } from '../types/traffic';

interface RequestDetailProps {
  entry: TrafficEntry | null;
  onOpenReplay: (entry: TrafficEntry) => void;
}

type Tab = 'headers' | 'body' | 'waterfall';

function formatBody(raw: string): string {
  if (!raw) return '(empty)';
  try {
    return JSON.stringify(JSON.parse(raw), null, 2);
  } catch {
    return raw;
  }
}

export const RequestDetail = memo(function RequestDetail({ entry, onOpenReplay }: RequestDetailProps) {
  const [tab, setTab] = useState<Tab>('headers');
  const [copiedResp, setCopiedResp] = useState(false);

  if (!entry) {
    return (
      <div className="flex h-full items-center justify-center bg-[#000000] p-8 text-center">
        <div className="max-w-sm">
          <p className="text-[14px] font-medium text-[#EDEDED]">Select a request to inspect</p>
          <p className="mt-1.5 text-[12px] text-[#737373]">
            View parsed HTTP headers, formatted JSON payloads, latency waterfalls, or modify and replay any request straight to your local service.
          </p>
        </div>
      </div>
    );
  }

  const ttfbPct = entry.durationMs > 0 ? Math.min(100, (entry.ttfbMs / entry.durationMs) * 100) : 50;
  const transferMs = Math.max(0, entry.durationMs - entry.ttfbMs);
  const transferPct = Math.max(0, 100 - ttfbPct);

  function copyResponseBody() {
    if (!entry) return;
    navigator.clipboard?.writeText(formatBody(entry.responseBody)).catch(() => {});
    setCopiedResp(true);
    window.setTimeout(() => setCopiedResp(false), 1400);
  }

  return (
    <section className="flex h-full min-h-0 flex-col bg-[#000000]">
      {/* Detail Header */}
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-[#222222] bg-[#0A0A0A] px-5 py-3.5">
        <div className="min-w-0">
          <div className="flex items-center gap-2.5">
            <span className="rounded border border-[#262626] bg-[#141414] px-2 py-0.5 font-mono text-[11px] font-semibold text-white">
              {entry.method}
            </span>
            <h2 className="truncate font-mono text-[13px] font-medium text-white">{entry.path}</h2>
          </div>
          <div className="mt-1 flex flex-wrap items-center gap-3 font-mono text-[11px] text-[#737373]">
            <span>
              Status <strong className="font-medium text-[#EDEDED]">{entry.statusCode} {entry.statusText}</strong>
            </span>
            <span>·</span>
            <span>
              Duration <strong className="font-medium text-[#EDEDED]">{entry.durationMs.toFixed(2)} ms</strong>
            </span>
            <span>·</span>
            <span>
              Payload <strong className="font-medium text-[#EDEDED]">{entry.bytesIn} B in / {entry.bytesOut} B out</strong>
            </span>
          </div>
        </div>

        <button
          onClick={() => onOpenReplay(entry)}
          className="inline-flex items-center gap-1.5 rounded-md border border-[#333333] bg-[#141414] px-3 py-1.5 text-[12px] font-medium text-white transition-colors hover:border-[#525252] hover:bg-[#1C1C1C] cursor-pointer"
        >
          <Play className="h-3 w-3 fill-current" />
          Modify &amp; Replay
        </button>
      </div>

      {/* Vercel Underline Tab Bar */}
      <div className="flex items-center gap-6 border-b border-[#222222] bg-[#0A0A0A] px-5">
        {(['headers', 'body', 'waterfall'] as const).map((id) => {
          const active = tab === id;
          return (
            <button
              key={id}
              onClick={() => setTab(id)}
              className={`relative py-2.5 text-[12px] font-medium capitalize transition-colors cursor-pointer ${
                active ? 'text-white' : 'text-[#888888] hover:text-[#EDEDED]'
              }`}
            >
              {id}
              {active ? (
                <motion.span
                  layoutId="vercel-tab-underline"
                  className="absolute inset-x-0 bottom-0 h-[2px] bg-white"
                />
              ) : null}
            </button>
          );
        })}
      </div>

      {/* Tab Content */}
      <div className="flex-1 overflow-y-auto p-5">
        {tab === 'headers' ? (
          <div className="grid gap-5 xl:grid-cols-2">
            <HeaderTable title="Request Headers" headers={entry.requestHeaders} />
            <HeaderTable title="Response Headers" headers={entry.responseHeaders} />
          </div>
        ) : null}

        {tab === 'body' ? (
          <div className="space-y-5">
            <div>
              <h3 className="mb-2 text-[11px] font-semibold uppercase tracking-wider text-[#737373]">
                Request Body
              </h3>
              <pre className="max-h-60 overflow-auto rounded-lg border border-[#222222] bg-[#0A0A0A] p-4 font-mono text-[12px] leading-relaxed text-[#D4D4D8]">
                {formatBody(entry.requestBody)}
              </pre>
            </div>
            <div>
              <div className="mb-2 flex items-center justify-between">
                <h3 className="text-[11px] font-semibold uppercase tracking-wider text-[#737373]">
                  Response Body
                </h3>
                <button
                  onClick={copyResponseBody}
                  className="inline-flex items-center gap-1 rounded border border-[#222222] bg-[#0A0A0A] px-2 py-0.5 text-[11px] text-[#A1A1AA] hover:border-[#333333] hover:text-white cursor-pointer"
                >
                  {copiedResp ? <Check className="h-3 w-3 text-[#45D483]" /> : <Copy className="h-3 w-3" />}
                  {copiedResp ? 'Copied' : 'Copy'}
                </button>
              </div>
              <pre className="max-h-96 overflow-auto rounded-lg border border-[#222222] bg-[#0A0A0A] p-4 font-mono text-[12px] leading-relaxed text-[#EDEDED]">
                {formatBody(entry.responseBody)}
              </pre>
            </div>
          </div>
        ) : null}

        {tab === 'waterfall' ? (
          <div className="rounded-lg border border-[#222222] bg-[#0A0A0A] p-5 space-y-4">
            <div className="space-y-1.5">
              <div className="flex items-center justify-between text-[12px]">
                <span className="text-[#A1A1AA]">Local Service TTFB (Time to First Byte)</span>
                <span className="font-mono text-[#3291FF]">{entry.ttfbMs.toFixed(2)} ms</span>
              </div>
              <div className="h-2.5 w-full overflow-hidden rounded-sm bg-[#1A1A1A]">
                <motion.div
                  initial={{ width: 0 }}
                  animate={{ width: `${ttfbPct}%` }}
                  transition={{ duration: 0.25 }}
                  className="h-full bg-[#3291FF]"
                />
              </div>
            </div>

            <div className="space-y-1.5">
              <div className="flex items-center justify-between text-[12px]">
                <span className="text-[#A1A1AA]">Response Body Transfer</span>
                <span className="font-mono text-[#45D483]">{transferMs.toFixed(2)} ms</span>
              </div>
              <div className="flex h-2.5 w-full overflow-hidden rounded-sm bg-[#1A1A1A]">
                <div style={{ width: `${ttfbPct}%` }} />
                <motion.div
                  initial={{ width: 0 }}
                  animate={{ width: `${transferPct}%` }}
                  transition={{ duration: 0.25, delay: 0.05 }}
                  className="h-full bg-[#45D483]"
                />
              </div>
            </div>

            <div className="flex items-center justify-between border-t border-[#222222] pt-3 text-[12px]">
              <span className="font-medium text-[#EDEDED]">Total Stream Duration</span>
              <span className="font-mono font-semibold text-white">{entry.durationMs.toFixed(2)} ms</span>
            </div>
          </div>
        ) : null}
      </div>
    </section>
  );
});

function HeaderTable({ title, headers }: { title: string; headers: Record<string, string> }) {
  const entries = Object.entries(headers || {});
  return (
    <div>
      <h3 className="mb-2 text-[11px] font-semibold uppercase tracking-wider text-[#737373]">{title}</h3>
      <div className="overflow-hidden rounded-lg border border-[#222222] bg-[#0A0A0A]">
        {entries.length === 0 ? (
          <p className="p-3 text-[12px] text-[#525252]">(none)</p>
        ) : (
          <div className="divide-y divide-[#1A1A1A]">
            {entries.map(([k, v]) => (
              <div key={k} className="grid grid-cols-[150px_1fr] gap-3 px-3.5 py-2 font-mono text-[12px]">
                <span className="truncate text-[#A1A1AA]">{k}</span>
                <span className="break-all text-[#EDEDED]">{v}</span>
              </div>
            ))}
          </div>
        )}
      </div>
    </div>
  );
}
