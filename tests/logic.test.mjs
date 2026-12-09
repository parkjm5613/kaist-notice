// Kotlin 소스의 정규식·TOTP 로직을 그대로 옮겨 검증 (안드로이드 빌드 없이 로직 확인용)
import { readFileSync } from 'node:fs';
import { createHmac } from 'node:crypto';
import assert from 'node:assert/strict';

const kt = readFileSync(new URL('../android/app/src/main/java/app/kaistnotice/Classifier.kt', import.meta.url), 'utf8');
function rx(name) {
  const m = kt.match(new RegExp(`val ${name} = Regex\\("((?:[^"\\\\]|\\\\.)*)"(, RegexOption.IGNORE_CASE)?\\)`));
  if (!m) throw new Error('regex not found: ' + name);
  return new RegExp(m[1].replace(/\\\\/g, '\\'), m[2] ? 'i' : '');
}
const WORK = rx('WORK'), ROLE = rx('ROLE'), RECRUIT = rx('RECRUIT'), PAY = rx('PAY'), LEARNER = rx('LEARNER'), UNPAID = rx('UNPAID');
const prefilter = (t, b) => { const x = `${t}\n${b}`; return WORK.test(x) || (ROLE.test(x) && RECRUIT.test(x)) || (RECRUIT.test(t) && PAY.test(x)); };
function rules(title, body) {
  const t = `${title}\n${body}`;
  if (WORK.test(title) || (WORK.test(body) && RECRUIT.test(title))) return { category: 'work', paid: !UNPAID.test(t) };
  const learnerOnly = LEARNER.test(title) && !ROLE.test(title);
  if (!learnerOnly && ROLE.test(t) && RECRUIT.test(t)) return { category: 'teach', paid: UNPAID.test(t) ? false : PAY.test(t) };
  return { category: 'none', paid: null };
}
const notify = r => r.category === 'work' ? r.paid !== false : r.category === 'teach' ? r.paid === true : false;

const cases = [
  ['2027학년도 겨울방학 교내 근로장학생 모집', '시급 10,320원', true],
  ['과학영재캠프 멘토 모집 안내', '활동비 30만원 지급', true],
  ['기초필수 과목 튜터 모집', '근무 시 수당 지급', true],
  ['연구실 사무보조 아르바이트 모집', '', true],
  ['과학영재캠프 멘티(참가자) 모집', '고등학생 대상, 참가비 무료', false],
  ['신입생 멘토링 프로그램 멘티 모집', '선배 멘토와 함께', false],
  ['봉사단 운영요원 모집', '무보수 봉사활동입니다', false],
  ['도서관 휴관 안내', '12월 휴관합니다', false],
  ['TA 모집 (일반물리)', '조교 장학금 지급', true],
];
let pass = 0;
for (const [t, b, want] of cases) {
  const got = notify(rules(t, b));
  assert.equal(got, want, `${t} → ${got}`); pass++;
}
assert.equal(prefilter('도서관 휴관 안내', '12월 휴관'), false);

// ---- TOTP (Totp.kt 와 같은 계산) ----
const ALPHA = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567';
function normalize(s) {
  s = s.trim();
  if (/^otpauth:\/\//i.test(s)) return (new URL(s).searchParams.get('secret') || '').toUpperCase().replace(/ /g, '');
  return s.toUpperCase().replace(/ /g, '').replace(/-/g, '').replace(/=+$/, '');
}
function b32(s) { let buf = 0, bits = 0; const out = []; for (const c of normalize(s)) { const v = ALPHA.indexOf(c); if (v < 0) throw Error(c); buf = ((buf << 5) | v) & 0xffff; bits += 5; if (bits >= 8) { out.push((buf >> (bits - 8)) & 0xff); bits -= 8; } } return Buffer.from(out); }
function totp(secret, ms, digits = 6) {
  const counter = BigInt(Math.floor(ms / 1000 / 30)); const msg = Buffer.alloc(8); msg.writeBigInt64BE(counter);
  const h = createHmac('sha1', b32(secret)).update(msg).digest(); const o = h[h.length - 1] & 0xf;
  const bin = ((h[o] & 0x7f) << 24) | ((h[o + 1] & 0xff) << 16) | ((h[o + 2] & 0xff) << 8) | (h[o + 3] & 0xff);
  return String(bin % 10 ** digits).padStart(digits, '0');
}
// RFC 6238 부록 B (SHA1, 비밀키 "12345678901234567890")
const S = 'GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ';
for (const [t, want] of [[59, '94287082'], [1111111109, '07081804'], [1111111111, '14050471'], [1234567890, '89005924'], [2000000000, '69279037']]) {
  assert.equal(totp(S, t * 1000, 8), want); pass++;
}
assert.equal(totp('gezd gnbv gy3t qojq gezd gnbv gy3t qojq', 59000), '287082');
assert.equal(totp('otpauth://totp/KAIST:x?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&issuer=KAIST', 59000), '287082');
console.log(`OK ${pass + 2} checks passed`);
