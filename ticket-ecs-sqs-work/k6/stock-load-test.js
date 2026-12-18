// 재고 부하 테스트: 재고 N장에 요청을 몰아 보내고 "정확히 N장만 팔렸는지" + 처리 속도를 확인합니다.
//
// 실행 예 (팀 k6 EC2 안에서, 샤드 수만 바꿔 1·4·8 비교):
//   source /opt/k6/env.sh      # TARGET_URL=http://api.ticket.internal (진입/보안 파트 Terraform이 만들어 둔 값)
//   k6 run -e STOCK=100 -e SHARDS=4 -e RATE=200 -e DURATION=30s stock-load-test.js
// 경로: k6 → api.ticket.internal(Route 53 내부 도메인) → WAF(k6 사설 IP는 요청 제한 예외) → Internal ALB → ECS
// 로컬에서 돌릴 때: k6 run -e TARGET_URL=http://localhost:8080 ... stock-load-test.js
//
// 흐름
//   setup    : 관리자 API로 새 티켓 재고 등록 (POST /api/admin/stocks, X-User-Role: ADMIN)
//   각 요청   : 예매 접수 (POST /api/queue/reservations) → 202 면 결과가 나올 때까지 상태 조회
//   teardown : 남은 재고 조회 → 팔린 수량이 재고를 넘지 않았는지 확인
//
// 환경 변수 (모두 생략 가능)
//   TARGET_URL 기본 http://api.ticket.internal (팀 k6 서버의 /opt/k6/env.sh 와 같은 이름. 예전 이름 BASE_URL도 받음)
//   STOCK     등록할 재고 (기본 100)
//   SHARDS    샤드 수 (기본 1)
//   RATE      초당 예매 요청 수 (기본 200)
//   DURATION  요청을 보내는 시간 (기본 30s)
//   VUS       미리 띄워 둘 가상 사용자 수 (기본 200)
//   POLL      true 면 접수 후 상태를 조회해 확정·매진을 셉니다 (기본 true)
//   TICKET_ID 재고를 등록할 티켓 ID (기본: 실행마다 새로 만듦)
//   RUN_ID    k6 실행 회차 ID (기본: 시작 시각으로 r-YYYYMMDD-HHMM, 한국 시간)
//             모든 요청에 X-Run-Id 헤더로 붙임 → 앱 지표 로그의 run_id 로 남아 Athena에서 회차별로 집계 (로그/분석 파트와 합의)

import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const BASE_URL = __ENV.TARGET_URL || __ENV.BASE_URL || 'http://api.ticket.internal';
const STOCK = parseInt(__ENV.STOCK || '100', 10);
const SHARDS = parseInt(__ENV.SHARDS || '1', 10);
const RATE = parseInt(__ENV.RATE || '200', 10);
const DURATION = __ENV.DURATION || '30s';
const VUS = parseInt(__ENV.VUS || '200', 10);
const POLL = (__ENV.POLL || 'true') === 'true';
const TICKET_ID = __ENV.TICKET_ID || `K6-${Date.now()}`;

// k6 시간 형식 → 초. "30s", "1m30s", "1.5s", "1500ms" 등 (ms 를 m 보다 먼저 봐야 1500ms 가 1500분이 되지 않음)
// 요청을 재고보다 충분히 보내는 실행인지 판단하는 데 씀
const DURATION_UNITS = { h: 3600, m: 60, s: 1, ms: 0.001, us: 0.000001, 'µs': 0.000001 };
function durationSeconds(d) {
  let total = 0;
  for (const [, n, unit] of d.matchAll(/(\d+(?:\.\d+)?)(ms|us|µs|h|m|s)/g)) {
    total += parseFloat(n) * DURATION_UNITS[unit];
  }
  return total;
}
// 보낼 요청 수가 재고 이상이면 "재고가 남김없이 정확히 다 팔렸는지"까지 검증 (아니면 초과 판매 여부만)
const FULL_RUN = RATE * durationSeconds(DURATION) >= STOCK;

const JSON_HEADERS = { 'Content-Type': 'application/json' };

// r-YYYYMMDD-HHMM (한국 시간). setup()에서 한 번만 만들어 모든 VU가 같은 값을 씀
// (init 코드는 VU마다 따로 실행돼서 여기서 만들면 VU마다 값이 달라질 수 있음)
function newRunId() {
  const kst = new Date(Date.now() + 9 * 60 * 60 * 1000);
  const p = (n) => String(n).padStart(2, '0');
  return `r-${kst.getUTCFullYear()}${p(kst.getUTCMonth() + 1)}${p(kst.getUTCDate())}`
    + `-${p(kst.getUTCHours())}${p(kst.getUTCMinutes())}`;
}

// 접수 단계
const accepted = new Counter('reservations_accepted');            // 202: 큐에 들어감
const rejectedSoldOut = new Counter('reservations_rejected_soldout'); // 409: 매진 플래그로 빠른 거절
const acceptErrors = new Counter('reservations_accept_errors');   // 그 밖의 응답
// 처리 결과 (POLL=true 일 때)
const confirmed = new Counter('reservations_confirmed');          // 재고 차감 성공
const soldOut = new Counter('reservations_soldout');              // 워커에서 매진(FAILED, SOLD_OUT)
const otherFailed = new Counter('reservations_other_failed');     // 그 밖의 FAILED 등
const stillPending = new Counter('reservations_still_pending');   // 제한 시간 안에 처리되지 않음
const endToEnd = new Trend('reservation_end_to_end_ms', true);    // 접수 ~ 결과 확정까지 걸린 시간

export const options = {
  scenarios: {
    spike: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: VUS,
      maxVUs: VUS * 2,
    },
  },
  thresholds: {
    // 핵심: 재고보다 많이 팔리면 실패 (초과 판매 0건)
    reservations_confirmed: [`count<=${STOCK}`],
    // 202·409 가 아닌 접수 응답(5xx, 404 등)은 0건이어야 함
    reservations_accept_errors: ['count<1'],
    // 매진(SOLD_OUT)이 아닌 처리 실패나, 제한 시간 안에 처리되지 않은 예매도 0건이어야 함
    // (모두 FAILED 로 끝나 confirmed=0 인 실행이 통과하지 않도록)
    reservations_other_failed: ['count<1'],
    reservations_still_pending: ['count<1'],
    // teardown 의 재고 검증(초과 판매 없음, FULL_RUN 이면 재고 소진)이 하나라도 실패하면 실행 실패
    'checks{verify:stock}': ['rate==1'],
    http_req_duration: ['p(95)<1000'],
  },
  // 202(접수)·409(매진 빠른 거절)·200(조회)은 정상 응답으로 봄
  // (k6 기본값은 4xx를 실패로 세서 http_req_failed 가 부풀려짐)
};

http.setResponseCallback(http.expectedStatuses(200, 201, 202, 409));

export function setup() {
  const runId = __ENV.RUN_ID || newRunId();
  const res = http.post(`${BASE_URL}/api/admin/stocks`,
    JSON.stringify({ ticketItemId: TICKET_ID, totalQuantity: STOCK, shardCount: SHARDS }),
    { headers: { ...JSON_HEADERS, 'X-User-Role': 'ADMIN', 'X-Run-Id': runId } });
  if (!check(res, { '재고 등록 201': (r) => r.status === 201 })) {
    throw new Error(`재고 등록 실패: ${res.status} ${res.body}`);
  }
  // threshold 를 건 카운터는 0 으로 한 번 기록해 둠 (한 번도 안 쌓인 지표는 판정에서 빠질 수 있어서)
  acceptErrors.add(0);
  otherFailed.add(0);
  stillPending.add(0);
  console.log(`재고 등록: run_id=${runId} ticket=${TICKET_ID} stock=${STOCK} shards=${SHARDS} rate=${RATE}/s duration=${DURATION}`);
  console.log(POLL
    ? '모드: POLL=true → 예매마다 처리 결과(확정·매진·실패)를 집계'
    : '모드: POLL=false → 처리 결과는 집계하지 않음. 정합성은 teardown 재고 검증으로만 판단');
  return { ticketItemId: TICKET_ID, runId };
}

export default function (data) {
  const userId = `k6-user-${__VU}-${__ITER}`;
  const startedAt = Date.now();
  const res = http.post(`${BASE_URL}/api/queue/reservations`,
    JSON.stringify({ ticketItemId: data.ticketItemId, quantity: 1 }),
    { headers: { ...JSON_HEADERS, 'X-User-Id': userId, 'X-Run-Id': data.runId }, tags: { name: 'accept' } });

  if (res.status === 409) {
    rejectedSoldOut.add(1);
    return;
  }
  if (res.status !== 202) {
    acceptErrors.add(1);
    return;
  }
  accepted.add(1);
  if (!POLL) {
    return;
  }

  const reservationId = res.json('data.reservationId');
  // 워커가 처리할 때까지 최대 약 15초 상태 조회
  for (let i = 0; i < 30; i++) {
    sleep(0.5);
    const s = http.get(`${BASE_URL}/api/queue/reservations/${reservationId}`,
      { headers: { 'X-User-Id': userId, 'X-Run-Id': data.runId }, tags: { name: 'status' } });
    if (s.status !== 200) {
      continue;
    }
    const status = s.json('data.status');
    if (status === 'PENDING') {
      continue;
    }
    endToEnd.add(Date.now() - startedAt);
    if (status === 'CONFIRMED') {
      confirmed.add(1);
    } else if (status === 'FAILED' && s.json('data.failReason') === 'SOLD_OUT') {
      soldOut.add(1);
    } else {
      otherFailed.add(1);
    }
    return;
  }
  stillPending.add(1);
}

export function teardown(data) {
  // 큐에 남은 메시지가 처리될 시간을 조금 기다린 뒤 실제 잔여 재고 확인
  // snapshot=true: 모든 샤드를 한순간 기준으로 읽음. 기본(표시용) 조회는 샤드를 하나씩 읽어,
  // 판매 중에는 실제로 0이 된 적이 없는데 0으로 보일 수 있어 "재고 소진" 검증에는 쓰지 않음.
  // 쓰기와 겹쳐 503이 오면 아래 반복에서 다시 조회함
  let remaining = null;
  for (let i = 0; i < 20; i++) {
    const res = http.get(`${BASE_URL}/api/admin/stocks/${data.ticketItemId}?snapshot=true`,
      { headers: { 'X-User-Role': 'ADMIN', 'X-Run-Id': data.runId } });
    // 마지막 시도의 결과만 반영: 앞에서 200을 받았어도 마지막이 실패면 "조회 실패"로 판정 (오래된 값을 쓰지 않음)
    remaining = res.status === 200 ? res.json('data.remaining') : null;
    if (remaining === 0) {
      break;
    }
    sleep(1);
  }
  // 음수가 나오면 조회는 됐지만 초과 판매 → "조회 성공"은 통과, "초과 판매 없음"은 실패
  const read = typeof remaining === 'number';
  const sold = read ? STOCK - remaining : null;
  console.log(`결과(run_id=${data.runId}): 재고 ${STOCK}장 중 ${read ? sold : '?'}장 판매, `
    + `남은 재고 ${read ? remaining : '조회 실패'} (샤드 ${SHARDS}개, ${FULL_RUN ? '재고 소진까지 검증' : '초과 판매만 검증'})`);
  // verify:stock 태그 → options.thresholds 의 checks{verify:stock} rate==1 로 실행 성공/실패에 연결
  const checks = {
    '잔여 재고 조회 성공': () => read,
    '판매 수량이 재고를 넘지 않음 (초과 판매 없음)': () => read && sold <= STOCK,
  };
  if (FULL_RUN) {
    checks['재고가 남김없이 판매됨 (정확히 재고 수만큼)'] = () => read && remaining === 0;
  }
  check(null, checks, { verify: 'stock' });
}
