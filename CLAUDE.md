# KAIST 공지 알리미 — Claude Code 작업 안내

개인용 안드로이드 앱. KAIST 포털 공지를 주기적으로 읽어, 사용자가 만든 **항목**(커스텀 분류)에 맞는 공지를 **AI만으로** 골라 푸시 알림을 보낸다. 배포는 GitHub Releases의 APK(사이드로드). Play 스토어는 쓰지 않는다.

## 답변·작업 방식 (사용자 요청)

- 항상 **한국어**로 답한다.
- 군더더기 없이 핵심만, 객관적으로. 섹션은 **굵은 제목**과 `---`로 나눈다. 수식은 LaTeX.
- 사용자의 판단을 옮겨 적지 말고 **자기 의견**을 함께 말한다.
- 공식 자료로 확인할 수 있는 사실(API 동작, 요금·한도 등)은 짐작하지 말고 공식 문서를 찾아 교차검증한 뒤 출처와 함께 답한다.
- 화면 문구는 존댓말 '-요'체, 짧게. "한도에 걸렸다"가 아니라 **"한도에 도달했다"**.
- 기간 표기는 **1일 · 3일 · 일주일 · 한 달**. 기간은 달력 날짜가 아니라 **지금부터 거슬러 올라간 시간**(1일 = 24시간, 한 달 = 30 × 24시간).

## 구조

```
android/app/src/main/java/app/kaistnotice/
  MainActivity.kt   WebView 껍데기 + JS 브리지(Bridge, @JavascriptInterface). 원격 화면(GitHub Pages의 app.html)을 불러옴
  SetupActivity.kt  계정 설정(네이티브 화면). 포털 ID/PW, 인증 메일, AI 키 입력 · 'AI 연결 확인' · '메일 연결 확인'
  Checker.kt        확인 작업: 새 공지(최근 50개) → 과거 공지 채우기(backfill) → AI 판단 대기 처리(catchUpAi)
  Classifier.kt     AI 판단만 (키워드·규칙 판단 없음). AI를 못 쓰면 'AI 판단 대기'(aiPending)로 둠
  Ai.kt             Gemini/Claude 호출, 사용 한도 기록(AI별), 사용량 기록, 키 확인(verify), 모델 목록·선택
  ClaudeChat.kt     '개인 커스텀' 대화 (항목 기준을 대화로 정함, <config>/<choices> 태그)
  Category.kt       항목(id, name, criteria, pay). 기본 항목 없음
  Store.kt          SharedPreferences + notices.json + bodies/*.html + known.txt + 진단 기록
  Portal.kt         포털 API (목록·쪽 단위 목록·상세)
  LoginDriver.kt    화면 없는 WebView로 SSO 자동 로그인. MailOtp.kt가 IMAP으로 인증번호를 읽음
  Scheduler.kt      AlarmManager + WorkManager(CheckWorker)
  Notifier.kt, Secrets.kt(Android Keystore AES-GCM), Ui.kt, PortalActivity.kt, LoginTestActivity.kt
web/app.html        앱 화면 전부(단일 파일). 브라우저로 열면 DEMO 모드(샘플 데이터)
web/index.html      설치 안내 페이지
tests/logic.test.mjs  node로 실행하는 로직 검사 (Kotlin 빌드 없이)
.github/workflows/build.yml  main push → 서명 APK 빌드 → Releases 'build-N' → version.json → Pages 배포
```

## 빌드·배포

- 로컬에서 Kotlin을 컴파일하지 않아도 된다. **main에 push하면 CI가 빌드**한다. 컴파일 오류는 `gh run view --log-failed`로 확인.
- 버전: `versionCode = github.run_number`, `versionName = 1.0.N`.
- 화면(app.html)만 바꾸면 앱 재설치 없이 다음 실행부터 반영된다(Pages). 네이티브를 바꾸면 새 APK 필요. 앱은 Pages의 `version.json`을 보고 업데이트 배너를 띄운다.
- 새 화면이 예전 APK에서도 돌도록, 새 브리지 함수는 `typeof A.fn === 'function'`으로 확인하고 쓴다.
- 검사: `node tests/logic.test.mjs`. 화면은 Playwright로 `web/app.html`을 열어(DEMO) 확인.
- CI Secrets: `KEYSTORE_B64`, `KEYSTORE_PASSWORD`. **서명 키를 바꾸면 기존 앱 위에 업데이트가 안 된다.** 서명 키 파일은 절대 저장소에 커밋하지 않는다(공개 저장소).

## 핵심 동작 (현재)

- **판단은 AI만.** 키워드 판단·사전 필터·'확인 필요' 없음. 항목 검색 범위 안의 공지는 하나도 빠짐없이 AI가 본다.
- **AI를 못 쓸 때**(키 없음·사용 한도 도달·오류): 판단을 멈추고 `aiPending`으로 둔다. AI를 쓸 수 있으면 catchUpAi가 최신순으로 이어서 판단(한 번에 3분). 본문을 못 받은 공지는 본문 없이 판단하지 않는다. 한 공지의 오류가 나머지를 막지 않게 `aiTries`로 뒤로 미룸.
- **푸시 알림**: 새로 올라온 공지 + 항목을 처음 만들었을 때의 최초 탐색(`initialSearchCats`). 기준 변경·범위 확대·과거 채우기로 찾은 공지는 알림 탭에만.
- **항목 알림 공지는 영구 보관.** 항목별 🗑 초기화(`dismissed`) → 하루 동안 ↺ 되돌리기(`reset_<id>` 기록).
- **검색 범위**: 항목 1일/3일/일주일/한 달(새 항목 기본 1일, 일주일·한 달은 토큰 경고, '저장' 눌러야 적용). 전체 공지 표시 기간 1일/3일/일주일/한 달(전체 공지 탭 제목 옆 드롭다운, AI 안 씀, 바로 적용).
- **과거 공지 채우기**: 포털 목록을 500개씩 쪽 단위로 받아 목록 정보만 저장(본문은 열 때 `loadBody`). 항목 범위 안은 `aiPending`으로 넣음. 기간을 늘리면 진행 기록을 지우고 첫 쪽부터 다시.
- **사용 한도**: AI(Gemini/Claude)별로 기록, 키를 바꾸면 지움. Gemini 하루 한도는 태평양 시간 자정(한국 오후 5시) 초기화. 한도는 **API 키가 아니라 Google Cloud 프로젝트 단위**.
- **모델**: 사용 한도 화면에서 하나 골라 판단·대화에 같이 씀(목록은 각 회사 모델 목록 API). 자동이면 Gemini는 최신 Flash부터 시도(`GEMINI_MODELS`), Claude는 판단 haiku · 대화 sonnet.
- Gemini 새 키 형식은 `AQ.`로 시작(헤더 `x-goog-api-key`). 요청 간격 4.5초.

## 포털 API (2026-12 확인)

- 목록: `GET https://portal.kaist.ac.kr/wz/api/board/recents?menuNo=21&pageIndex=N&recordCountPerPage=M` → `{data:[…], page:{totalRecord}}`. 최신순. `pageIndex`, `recordCountPerPage`(500 확인) 모두 작동.
- 행 필드: `pstNo, regDt "2026.12.10 16:07:45", pstTtl, pstWrtrDeptNm, pstWrtrNm, boardNm, boardNo, delYn, atchFileCnt` 등. 하루 약 7개.
- 상세: `/wz/api/board/recents/{id}` (`pstCn`가 본문 HTML). 세션이 없으면 목록이 HTTP 500 → `SessionExpired`.

## 보안 규칙 (지킬 것)

- 계정 정보·API 키는 Android Keystore로 암호화해 폰에만 저장. 키 입력은 **네이티브 화면에서만**, 웹 화면으로 키를 넘기지 않는다.
- 계정 정보는 `*.kaist.ac.kr` 페이지에만 입력. 비밀번호·인증번호·키를 로그에 남기지 않는다(진단 기록은 영어, 값 없이).
- 공용 API 키를 APK에 넣지 않는다(저장소가 공개).

## 사용자에게 제안했지만 아직 결정 안 된 것

1. **초기 탐색 속도 개선**: 새 항목은 그 항목 범위·그 항목 기준으로만 판단 / 공지 10개씩 묶어 한 요청으로 판단 / 판단 시 Gemini thinking 끄기 / 초기 탐색은 3분 제한 없이 끝까지.
2. 사용 한도 기록을 **모델별**로 (대화가 한도에 도달해도 판단은 계속).
3. 공지 하나 판단할 때마다 바로 저장 (앱이 중간에 종료되면 같은 알림이 한 번 더 갈 수 있음).
4. 이름: 전체 공지 기간은 '표시 기간', 항목 기간은 '검색 기간'으로.
