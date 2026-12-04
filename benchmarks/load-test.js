import http from 'k6/http';
import { check, sleep } from 'k6';

export const options = {
  stages: [
    { duration: '10s', target: 20 },
    { duration: '20s', target: 50 },
    { duration: '10s', target: 0 },
  ],
  thresholds: {
    http_req_failed: ['rate<0.01'],
    http_req_duration: ['p(99)<150'],
  },
};

const TARGET_URL = __ENV.TARGET_URL || 'http://127.0.0.1:8080';
const SUBDOMAIN = __ENV.TUNNEL_SUBDOMAIN || 'api-demo';

export default function () {
  const res = http.get(`${TARGET_URL}/health`, {
    headers: {
      Host: `${SUBDOMAIN}.yourdomain.dev`,
    },
  });
  check(res, {
    'status is 200': (r) => r.status === 200,
  });
  sleep(0.05);
}
