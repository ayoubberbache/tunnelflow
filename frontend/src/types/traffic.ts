export interface TrafficEntry {
  id: string;
  streamId: number;
  timestamp: string;
  method: string;
  path: string;
  requestHeaders: Record<string, string>;
  requestBody: string;
  statusCode: number;
  statusText: string;
  responseHeaders: Record<string, string>;
  responseBody: string;
  ttfbMs: number;
  durationMs: number;
  bytesIn: number;
  bytesOut: number;
  replayed: boolean;
}

export interface TunnelStatus {
  connected: boolean;
  subdomain: string;
  publicUrl: string;
  localTarget: string;
  edgeServer: string;
  rttMs: number;
  activeStreams: number;
  bytesIn: number;
  bytesOut: number;
}
