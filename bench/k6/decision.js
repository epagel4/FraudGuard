// Carga em taxa constante (open model): o k6 dispara RATE req/s independentemente das respostas,
// então lentidão no servidor aparece como latência (sem coordinated omission).
//   PROTOCOL=grpc|rest  RATE=2000  DURATION=2m  TARGET=localhost
import grpc from 'k6/net/grpc';
import http from 'k6/http';
import { check } from 'k6';

const PROTOCOL = __ENV.PROTOCOL || 'grpc';
const RATE = Number(__ENV.RATE || 2000);
const TARGET = __ENV.TARGET || 'localhost';

export const options = {
  discardResponseBodies: false,
  summaryTrendStats: ['min', 'med', 'p(90)', 'p(99)', 'p(99.9)', 'max'],
  scenarios: {
    load: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: __ENV.DURATION || '2m',
      preAllocatedVUs: Number(__ENV.VUS || 200),
      maxVUs: 1000,
    },
  },
  thresholds: {
    // meta do projeto; o k6 sai com código != 0 se falhar
    [PROTOCOL === 'grpc' ? 'grpc_req_duration' : 'http_req_duration']: ['p(99)<30'],
    checks: ['rate>0.999'],
    dropped_iterations: ['count<' + Math.ceil(RATE * 0.001 * 120)],
  },
};

const client = new grpc.Client();
client.load(['../../decision-service/src/main/proto'], 'fraudguard/v1/decision.proto');

const CHANNELS = ['POS', 'ECOMMERCE', 'ATM'];
const MCCS = [5411, 5812, 5912, 5999, 4111, 5541, 6051, 7995, 4829];
const COUNTRIES = ['BR', 'BR', 'BR', 'BR', 'AR', 'US', 'PT'];

function tx() {
  const card = Math.floor(Math.random() * 100000);
  return {
    txId: `${__VU}-${__ITER}-${Date.now()}`,
    cardId: `card-${card}`,
    customerId: `cust-${card}`,
    merchantId: `m-${Math.floor(Math.random() * 5000)}`,
    mcc: MCCS[Math.floor(Math.random() * MCCS.length)],
    // cauda longa: maioria pequena, poucos valores altos
    amountMinor: Math.floor(Math.exp(Math.random() * 11)) + 100,
    currency: 'BRL',
    eventTimeMs: Date.now(),
    lat: -23.5 + Math.random(),
    lon: -46.6 + Math.random(),
    country: COUNTRIES[Math.floor(Math.random() * COUNTRIES.length)],
    deviceId: `dev-${card}-${Math.floor(Math.random() * 3)}`,
    ip: `10.${card % 256}.${Math.floor(Math.random() * 256)}.1`,
    channel: CHANNELS[Math.floor(Math.random() * CHANNELS.length)],
  };
}

export default function () {
  if (PROTOCOL === 'grpc') {
    if (__ITER === 0) client.connect(`${TARGET}:9090`, { plaintext: true });
    const r = client.invoke('fraudguard.v1.DecisionService/Evaluate', tx(), { timeout: '1s' });
    check(r, { ok: (x) => x && x.status === grpc.StatusOK && x.message.outcome });
  } else {
    const r = http.post(`http://${TARGET}:8080/v1/decisions`, JSON.stringify(tx()), {
      headers: { 'Content-Type': 'application/json' },
      timeout: '1s',
    });
    check(r, { ok: (x) => x.status === 200 && x.json('outcome') });
  }
}
