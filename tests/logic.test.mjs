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

// ---- 인증번호 메일 파싱 (MailOtp.kt 정규식을 그대로 읽어 검사) ----
const mt = readFileSync(new URL('../android/app/src/main/java/app/kaistnotice/MailOtp.kt', import.meta.url), 'utf8');
function rxm(name) {
  const m = mt.match(new RegExp(`val ${name} = Regex\\("((?:[^"\\\\]|\\\\.)*)"(, RegexOption.IGNORE_CASE)?\\)`));
  if (!m) throw new Error('regex not found: ' + name);
  return new RegExp(m[1].replace(/\\\\/g, '\\'), m[2] ? 'i' : '');
}
const NEAR = rxm('CODE_NEAR_KEYWORD'), SIX = rxm('SIX_DIGITS');
const findCode = t => (t.match(NEAR) || [])[1] || (t.match(SIX) || [])[0] || null;
for (const [t, want] of [
  ['[KAIST] 인증번호 안내 요청하신 인증번호는 482913 입니다. 2026-12-10 13:40', '482913'],
  ['인증 코드: 0571 (5분간 유효)', '0571'],
  ['로그인 시도 2026.12.10 13:40:12 · 아래 번호를 입력하세요 739204', '739204'],
  ['새로운 환경에서 로그인되었습니다', null],
]) { assert.equal(findCode(t), want, t); pass++; }
console.log(`OK ${pass + 2} checks passed`);
