# KAIST 공지 알리미

KAIST 포털 공지 중 **사용자가 만든 항목**에 맞는 공지를 AI(Gemini 또는 Claude)가 골라 알려 주는 개인용 안드로이드 앱. 기본 항목은 없다.

## 구조

```
android/   네이티브 앱 (Kotlin) — 자동 로그인, 15분 주기 확인, 알림, 암호화 저장
web/       index.html  설치 홈페이지 (APK 다운로드 버튼)
           app.html    앱 화면. 앱은 GitHub Pages의 이 파일을 불러와 그림 → 화면 수정은 재설치 없이 반영
tests/     로직 검사 (node tests/logic.test.mjs)
CLAUDE.md  Claude Code로 이어서 작업할 때 읽는 안내
.github/   main에 push하면 APK 빌드 → Releases 게시 → Pages 배포
```

## 동작

1. 알람(절전 중에도 울리는 `setAndAllowWhileIdle`) → 15분마다 확인 작업 실행
2. 포털 공지 API(`/wz/api/board/recents`) 조회. 세션이 풀려 있으면 화면 없는 WebView로 SSO 자동 로그인
   (ID/PW 탭 → 2차 인증 '외부 메일' → 메일(IMAP)에서 인증번호 읽기 → 새 기기 등록 → 포털)
3. 새 공지 본문 수집 → 사용자가 만든 항목 기준으로 AI(Gemini 또는 Claude)가 판단 → 저장 → 맞으면 알림. AI를 못 쓰면 판단을 미뤘다가 이어서 함 (키워드 판단 없음)
4. 알림을 누르면 앱 안에서 공지 원문 표시

## 보안

- 포털 아이디·비밀번호, 인증 메일 주소·앱 비밀번호, AI API 키(Gemini·Claude): Android Keystore(AES-256-GCM)로 암호화해 앱 전용 저장소에만 저장. 백업·기기 이전 제외
- 인증 메일은 KAIST 인증번호만 받는 전용 메일을 권장 (앱 비밀번호가 유출돼도 그 메일함만 노출)
- 입력은 네이티브 화면(SetupActivity, 캡처 차단)에서만. 웹 화면(app.html)이 쓰는 Bridge는 계정 정보를 읽을 수 없음
- 계정 정보는 `kaist.ac.kr` 페이지에만 입력. 로그인 WebView는 다른 도메인 이동을 차단
- ID/PW는 실행당 1회만 제출, 거부되면 자동 로그인을 멈춤(계정 잠금 방지)
- 진단 기록에 입력값은 남기지 않음

## 최초 설정 (GitHub)

1. 저장소 Settings → Pages → Source: **GitHub Actions**
2. Settings → Secrets and variables → Actions에 두 개 등록
   - `KEYSTORE_B64`: 서명 키(release.jks)의 base64
   - `KEYSTORE_PASSWORD`: 서명 키 비밀번호
   - 서명 키가 바뀌면 앱 업데이트가 안 되므로(재설치 필요) 이 두 값은 한 번 정한 뒤 유지
3. main에 push → Actions 완료 후 `https://<아이디>.github.io/<저장소>/` 에서 설치

## 아직 실기기로 확인하지 못한 부분

- KAIST 2차 인증 화면의 '외부 메일' 선택지·발송 버튼 선택자 (CS350_KaistEvents와 같은 선택자. 실패 시 진단 정보에 화면 구조가 기록됨)
- 화면 없는 WebView 로그인이 기종별로 정상 동작하는지 (안 되면 '로그인 과정 보기'로 대체 가능)

## 참고한 공개 코드

- SPARCS new-ara-api `apps/kaist/portal/crawler.py` — 포털 공지 API 구조
- CS350_KaistEvents `backend/src/connection.py`, `kaist_sync.py` — SSO 로그인 흐름, 목록 API 페이지 파라미터
