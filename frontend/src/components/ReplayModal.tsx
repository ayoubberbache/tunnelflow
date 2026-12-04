import { motion } from 'framer-motion';
import { Send, X } from 'lucide-react';
import { useEffect, useState, useTransition } from 'react';
import type { TrafficEntry } from '../types/traffic';

interface ReplayModalProps {
  entry: TrafficEntry;
  onClose: () => void;
  onReplayed: (newEntry: TrafficEntry) => void;
}

export default function ReplayModal({ entry, onClose, onReplayed }: ReplayModalProps) {
  const [method, setMethod] = useState(entry.method);
  const [path, setPath] = useState(entry.path);
  const [headersJson, setHeadersJson] = useState(() =>
    JSON.stringify(entry.requestHeaders || {}, null, 2)
  );
  const [body, setBody] = useState(entry.requestBody || '');
  const [error, setError] = useState<string | null>(null);
  const [isPending, startTransition] = useTransition();

  useEffect(() => {
    function onKeyDown(e: KeyboardEvent) {
      if (e.key === 'Escape') onClose();
    }
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [onClose]);

  function handleSend() {
    setError(null);
    let parsedHeaders: Record<string, string> = {};
    try {
      parsedHeaders = JSON.parse(headersJson || '{}');
    } catch {
      setError('Headers must be valid JSON.');
      return;
    }

    startTransition(async () => {
      try {
        const res = await fetch('/api/replay', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ method, path, headers: parsedHeaders, body }),
        });
        if (!res.ok) {
          throw new Error(`Replay failed with HTTP ${res.status}`);
        }
        const created: TrafficEntry = await res.json();
        onReplayed(created);
        onClose();
      } catch (e) {
        setError(e instanceof Error ? e.message : 'Replay failed');
      }
    });
  }

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/80 p-4">
      <motion.div
        initial={{ opacity: 0, scale: 0.98, y: 6 }}
        animate={{ opacity: 1, scale: 1, y: 0 }}
        transition={{ duration: 0.15 }}
        className="w-full max-w-2xl rounded-lg border border-[#262626] bg-[#0A0A0A] shadow-2xl"
      >
        <div className="flex items-center justify-between border-b border-[#222222] px-5 py-3.5">
          <h2 className="text-[14px] font-semibold text-white">Modify &amp; Replay Request</h2>
          <button
            onClick={onClose}
            className="rounded p-1 text-[#737373] hover:bg-[#171717] hover:text-white cursor-pointer"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        <div className="space-y-4 p-5">
          <div className="flex gap-2">
            <select
              value={method}
              onChange={(e) => setMethod(e.target.value)}
              className="rounded-md border border-[#262626] bg-[#000000] px-3 py-1.5 font-mono text-[12px] text-white focus:border-[#525252] focus:outline-none"
            >
              {['GET', 'POST', 'PUT', 'PATCH', 'DELETE', 'HEAD'].map((m) => (
                <option key={m} value={m}>
                  {m}
                </option>
              ))}
            </select>
            <input
              type="text"
              value={path}
              onChange={(e) => setPath(e.target.value)}
              className="flex-1 rounded-md border border-[#262626] bg-[#000000] px-3 py-1.5 font-mono text-[12px] text-white focus:border-[#525252] focus:outline-none"
            />
          </div>

          <div>
            <label className="mb-1.5 block text-[11px] font-semibold uppercase tracking-wider text-[#737373]">
              Headers (JSON)
            </label>
            <textarea
              rows={5}
              value={headersJson}
              onChange={(e) => setHeadersJson(e.target.value)}
              className="w-full rounded-md border border-[#262626] bg-[#000000] p-3 font-mono text-[12px] text-[#EDEDED] focus:border-[#525252] focus:outline-none"
            />
          </div>

          <div>
            <label className="mb-1.5 block text-[11px] font-semibold uppercase tracking-wider text-[#737373]">
              Body
            </label>
            <textarea
              rows={5}
              value={body}
              onChange={(e) => setBody(e.target.value)}
              className="w-full rounded-md border border-[#262626] bg-[#000000] p-3 font-mono text-[12px] text-[#EDEDED] focus:border-[#525252] focus:outline-none"
            />
          </div>

          {error ? <p className="text-[12px] text-[#F87171]">{error}</p> : null}
        </div>

        <div className="flex justify-end gap-2 border-t border-[#222222] px-5 py-3.5">
          <button
            onClick={onClose}
            className="rounded-md border border-[#262626] bg-[#0A0A0A] px-3.5 py-1.5 text-[12px] font-medium text-[#A1A1AA] hover:border-[#3F3F46] hover:text-white cursor-pointer"
          >
            Cancel
          </button>
          <button
            onClick={handleSend}
            disabled={isPending}
            className="inline-flex items-center gap-1.5 rounded-md bg-white px-3.5 py-1.5 text-[12px] font-medium text-black hover:bg-[#E5E5E5] disabled:opacity-50 cursor-pointer"
          >
            <Send className="h-3.5 w-3.5" />
            {isPending ? 'Replaying...' : 'Send to Local Service'}
          </button>
        </div>
      </motion.div>
    </div>
  );
}
