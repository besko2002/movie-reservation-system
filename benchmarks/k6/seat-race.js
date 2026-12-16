/**
 * CineBook 200-VU Concurrent Seat-Race Concurrency Benchmark (k6)
 *
 * Proves zero double-bookings under 200 simultaneous virtual users racing for the exact same seat
 * in one showtime, while measuring p95/p99 latency against the partial unique index
 * `ux_active_seat_per_schedule`.
 *
 * Usage:
 *   # 1. Start the API with generous IP rate-limit ceilings for local load testing:
 *   AUTH_REGISTRATIONS_PER_IP=500 BOOKING_SEAT_HOLDS_PER_IP=500 ./mvnw spring-boot:run
 *
 *   # 2. Run the benchmark:
 *   k6 run benchmarks/k6/seat-race.js
 *
 *   # Optional overrides:
 *   BASE_URL=http://localhost:8080 ADMIN_EMAIL=admin@cinema.local ADMIN_PASSWORD=Admin@12345 k6 run benchmarks/k6/seat-race.js
 */
import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const ADMIN_EMAIL = __ENV.ADMIN_EMAIL || 'admin@cinema.local';
const ADMIN_PASSWORD = __ENV.ADMIN_PASSWORD || 'Admin@12345';
const VU_COUNT = Number(__ENV.VUS || 200);

const raceWinners = new Counter('race_winners');
const raceConflicts = new Counter('race_conflicts');
const unexpectedStatuses = new Counter('unexpected_statuses');
const holdLatency = new Trend('seat_hold_latency_ms', true);

export const options = {
  scenarios: {
    hot_seat_race: {
      executor: 'per-vu-iterations',
      vus: VU_COUNT,
      iterations: 1,
      maxDuration: '60s',
    },
  },
  thresholds: {
    race_winners: ['count==1'],
    unexpected_statuses: ['count==0'],
    seat_hold_latency_ms: ['p(95)<500', 'p(99)<1000'],
  },
};

function jsonHeaders(token) {
  const headers = { 'Content-Type': 'application/json' };
  if (token) {
    headers.Authorization = `Bearer ${token}`;
  }
  return headers;
}

export function setup() {
  // 1. Authenticate as ADMIN
  const loginRes = http.post(
    `${BASE_URL}/api/auth/login`,
    JSON.stringify({ email: ADMIN_EMAIL, password: ADMIN_PASSWORD }),
    { headers: jsonHeaders() },
  );
  if (loginRes.status !== 200) {
    throw new Error(`Admin login failed (${loginRes.status}): ${loginRes.body}`);
  }
  const adminToken = loginRes.json('accessToken');
  const runId = Date.now();

  // 2. Create a dedicated hall, genre, movie, and future showtime
  const theaterRes = http.post(
    `${BASE_URL}/api/theaters`,
    JSON.stringify({
      name: `Bench Hall ${runId}`,
      location: 'Benchmark Wing',
      totalRows: 5,
      seatsPerRow: 10,
      vipRows: ['A'],
    }),
    { headers: jsonHeaders(adminToken) },
  );
  if (theaterRes.status !== 201) {
    throw new Error(`Theater creation failed (${theaterRes.status}): ${theaterRes.body}`);
  }
  const theaterId = theaterRes.json('id');

  const genreRes = http.post(
    `${BASE_URL}/api/genres`,
    JSON.stringify({ name: `BenchGenre-${runId}` }),
    { headers: jsonHeaders(adminToken) },
  );
  if (genreRes.status !== 201) {
    throw new Error(`Genre creation failed (${genreRes.status}): ${genreRes.body}`);
  }
  const genreId = genreRes.json('id');

  const movieRes = http.post(
    `${BASE_URL}/api/movies`,
    JSON.stringify({
      title: `Concurrency Stress Test ${runId}`,
      description: 'Automated 200-VU seat race benchmark',
      durationMinutes: 120,
      releaseDate: '2026-01-01',
      genreIds: [genreId],
    }),
    { headers: jsonHeaders(adminToken) },
  );
  if (movieRes.status !== 201) {
    throw new Error(`Movie creation failed (${movieRes.status}): ${movieRes.body}`);
  }
  const movieId = movieRes.json('id');

  const startTime = new Date(Date.now() + 24 * 3600 * 1000).toISOString();
  const scheduleRes = http.post(
    `${BASE_URL}/api/schedules`,
    JSON.stringify({
      movieId,
      theaterId,
      startTime,
      basePrice: 12.5,
      vipPrice: 20.0,
    }),
    { headers: jsonHeaders(adminToken) },
  );
  if (scheduleRes.status !== 201) {
    throw new Error(`Schedule creation failed (${scheduleRes.status}): ${scheduleRes.body}`);
  }
  const scheduleId = scheduleRes.json('id');

  // 3. Pick the target hot seat (first VIP seat A1)
  const seatMapRes = http.get(`${BASE_URL}/api/schedules/${scheduleId}/seats`);
  if (seatMapRes.status !== 200) {
    throw new Error(`Seat map fetch failed (${seatMapRes.status}): ${seatMapRes.body}`);
  }
  const targetSeatId = seatMapRes.json('seats.0.seatId');

  // 4. Pre-register one distinct user per VU so per-user limits never mask DB concurrency
  const tokens = [];
  for (let i = 0; i < VU_COUNT; i++) {
    const email = `bench-${runId}-vu${i}@example.com`;
    const regRes = http.post(
      `${BASE_URL}/api/auth/register`,
      JSON.stringify({
        name: `Bench Guest ${i}`,
        email,
        password: 'Bench@Password1',
      }),
      { headers: jsonHeaders() },
    );
    if (regRes.status !== 201) {
      throw new Error(
        `User registration #${i} failed (${regRes.status}). `
          + `Ensure AUTH_REGISTRATIONS_PER_IP >= ${VU_COUNT}: ${regRes.body}`,
      );
    }
    tokens.push(regRes.json('accessToken'));
  }

  return { adminToken, scheduleId, targetSeatId, tokens };
}

export default function (data) {
  const token = data.tokens[(__VU - 1) % data.tokens.length];
  const res = http.post(
    `${BASE_URL}/api/seat-reservations`,
    JSON.stringify({
      scheduleId: data.scheduleId,
      seatIds: [data.targetSeatId],
    }),
    { headers: jsonHeaders(token) },
  );

  holdLatency.add(res.timings.duration);

  if (res.status === 201) {
    raceWinners.add(1);
  } else if (res.status === 409) {
    raceConflicts.add(1);
  } else {
    unexpectedStatuses.add(1);
  }

  check(res, {
    'status is 201 (winner) or 409 (conflict)': (r) => r.status === 201 || r.status === 409,
  });
}

export function teardown(data) {
  const occRes = http.get(
    `${BASE_URL}/api/admin/reports/occupancy/${data.scheduleId}`,
    { headers: jsonHeaders(data.adminToken) },
  );
  const heldSeats = occRes.status === 200 ? occRes.json('heldSeats') : -1;
  const seatMapRes = http.get(`${BASE_URL}/api/schedules/${data.scheduleId}/seats`);
  const targetStatus = seatMapRes.status === 200 ? seatMapRes.json('seats.0.status') : 'UNKNOWN';

  check(occRes, {
    'occupancy confirms exactly 1 held seat (zero double bookings)': () => heldSeats === 1,
    'seat map shows target seat HELD': () => targetStatus === 'HELD',
  });
}
