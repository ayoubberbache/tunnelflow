import { Check, Copy, ArrowRight, Play, Trash2 } from 'lucide-react';
import { memo, useState } from 'react';
import type { TunnelStatus } from '../types/traffic';

interface TopBarProps {
  status: TunnelStatus | null;
  wsConnected: boolean;
  requestCount: number;
  onClear: () => void;
  onSendTest: () => void;
  testing: boolean;
}

export const TopBar = memo(function TopBar({
  status,
  wsConnected,
  requestCount,
  onClear,
  onSendTest,
  testing,
}: TopBarProps) {
  const [copied, setCopied] = useState(false);
  const online = Boolean(status?.connected);
  const publicUrl = status?.publicUrl || 'http://pixel-forge.localhost:18080';

  function handleCopy() {
    navigator.clipboard?.writeText(publicUrl).catch(() => {});
    setCopied(true);
    window.setTimeout(() => setCopied(false), 1400);
  }

  return (
    <header className="flex h-14 shrink-0 items-center justify-between gap-4 border-b border-[#222222] bg-[#000000] px-5">
      {/* Left: Brand + Status + Route */}
      <div className="flex min-w-0 items-center gap-3.5">
        <div className="flex items-center gap-2.5">
          {/* Minimal TunnelFlow geometric conduit mark */}
          <div className="flex h-7 w-7 items-center justify-center rounded-md bg-white text-black">
            <svg width="18" height="18" viewBox="0 0 24 24" fill="none">
              <path d="M6.5 8.5L10 12L6.5 15.5" stroke="currentColor" strokeWidth="2.1" strokeLinecap="round" strokeLinejoin="round" />
              <path d="M12.5 8.5L16 12L12.5 15.5" stroke="currentColor" strokeWidth="2.1" strokeLinecap="round" strokeLinejoin="round" />
              <circle cx="17.75" cy="12" r="1.35" fill="currentColor" />
            </svg>
          </div>
          <span className="text-[14px] font-semibold tracking-tight text-white">TunnelFlow</span>
        </div>

        <span className="text-[#333333]">/</span>

        <div className="flex items-center gap-2">
          <span
            className={`inline-flex items-center gap-1.5 rounded-full border px-2.5 py-0.5 text-[11px] font-medium ${
              online
                ? 'border-[#1B3B2B] bg-[#0B1F15] text-[#45D483]'
                : 'border-[#3D2C14] bg-[#1E160A] text-[#F5A623]'
            }`}
          >
            <span className={`h-1.5 w-1.5 rounded-full ${online ? 'bg-[#45D483]' : 'bg-[#F5A623]'}`} />
            {online ? 'Online' : 'Reconnecting'}
          </span>

          <span
            className={`hidden sm:inline-flex items-center gap-1.5 rounded-full border px-2.5 py-0.5 text-[11px] font-medium ${
              wsConnected
                ? 'border-[#1E3A5F] bg-[#0A192F] text-[#3291FF]'
                : 'border-[#3B1B24] bg-[#210D13] text-[#F87171]'
            }`}
          >
            <span className={`h-1.5 w-1.5 rounded-full ${wsConnected ? 'bg-[#3291FF]' : 'bg-[#F87171]'}`} />
            {wsConnected ? 'Live' : 'Offline'}
          </span>
        </div>

        <div className="hidden lg:flex items-center gap-2 rounded-md border border-[#222222] bg-[#0A0A0A] px-2.5 py-1 text-[12px] font-mono">
          <a
            href={publicUrl}
            target="_blank"
            rel="noreferrer"
            className="text-[#EDEDED] hover:text-[#3291FF] hover:underline truncate max-w-[260px]"
          >
            {publicUrl}
          </a>
          <button
            onClick={handleCopy}
            title="Copy public URL"
            className="rounded p-0.5 text-[#666666] transition-colors hover:text-white cursor-pointer"
          >
            {copied ? <Check className="h-3 w-3 text-[#45D483]" /> : <Copy className="h-3 w-3" />}
          </button>
          <ArrowRight className="h-3 w-3 text-[#525252]" />
          <span className="text-[#888888]">{status?.localTarget || 'http://127.0.0.1:3000'}</span>
        </div>
      </div>

      {/* Right: Actions */}
      <div className="flex items-center gap-2">
        <button
          onClick={onSendTest}
          disabled={testing}
          className="inline-flex items-center gap-1.5 rounded-md bg-white px-3 py-1.5 text-[12px] font-medium text-black transition-colors hover:bg-[#E5E5E5] disabled:opacity-50 cursor-pointer"
        >
          <Play className="h-3 w-3 fill-current" />
          {testing ? 'Sending...' : 'Send Test Request'}
        </button>

        <button
          onClick={onClear}
          disabled={requestCount === 0}
          className="inline-flex items-center gap-1.5 rounded-md border border-[#222222] bg-[#0A0A0A] px-3 py-1.5 text-[12px] font-medium text-[#A1A1AA] transition-colors hover:border-[#333333] hover:text-white disabled:opacity-40 disabled:pointer-events-none cursor-pointer"
        >
          <Trash2 className="h-3.5 w-3.5" />
          <span>Clear</span>
        </button>
      </div>
    </header>
  );
});
