# yt-private-uploader

동영상을 유튜브에 비공개(private)로 백그라운드 업로드하는 Android 앱.

- 패키지: com.mdkdw1.ytprivateuploader
- Google Sign-In + YouTube Data API v3 (youtube.upload 스코프) + Google Drive (drive 스코프)
- 구글 드라이브 업로드는 MyDrive의 `YT-up` 폴더(`1wNjPdoiwU-VB2s0puwylnMNttgYJkoAI`)로 저장(폴더가 없으면 이름으로 찾고, 없으면 새로 만듦)
- 드라이브에 **같은 이름·크기**의 파일이 이미 있으면 업로드를 건너뛰고 `건너뜀` 상태로 표시
- 포그라운드 서비스 + resumable upload

## 최초 설정 (필수)

1. Google Cloud Console에서 프로젝트 생성, YouTube Data API v3 사용 설정
2. OAuth 동의 화면 구성, 테스트 사용자에 본인 계정 추가
3. OAuth 클라이언트 ID(Android) 생성: 패키지 이름 com.mdkdw1.ytprivateuploader, SHA-1 지문 등록

## 관련 링크

- 앱 소개 페이지(GitHub Pages): https://mdkdw1-ui.github.io/yt-private-uploader/
- 개인정보처리방침: https://mdkdw1-ui.github.io/yt-private-uploader/privacy.html
- 서버 자동 업로더(oravm2, Drive → YouTube 비공개, 6개/24시간 쿨다운): [`server/README.md`](server/README.md)
