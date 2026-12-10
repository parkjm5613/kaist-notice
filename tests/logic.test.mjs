// Kotlin 소스의 정규식·TOTP 로직을 그대로 옮겨 검증 (안드로이드 빌드 없이 로직 확인용)
import { readFileSync } from 'node:fs';
import { createHmac } from 'node:crypto';
import assert from 'node:assert/strict';

// 공지 판단은 AI만: Classifier.kt에 키워드·규칙 판단이 남아 있지 않은지
const kt = readFileSync(new URL('../android/app/src/main/java/app/kaistnotice/Classifier.kt', import.meta.url), 'utf8');
assert.ok(!/val [A-Z_]+ = Regex/.test(kt), 'Classifier.kt must not contain keyword regexes');
assert.ok(!/fun rules\(|fun prefilter\(/.test(kt), 'no rule-based judging');
let pass = 2;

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
console.log(`OK ${pass} checks passed`);
