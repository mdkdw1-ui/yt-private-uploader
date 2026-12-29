# yt-private-uploader

동영상을 유튜브에 비공개(private)로 백그라운드 업로드하는 Android 앱.

- 패키지: com.mdkdw1.ytprivateuploader
- Google Sign-In + YouTube Data API v3 (youtube.upload 스코프)
- 포그라운드 서비스 + resumable upload

## 최초 설정 (필수)

1. Google Cloud Console에서 프로젝트 생성, YouTube Data API v3 사용 설정
2. OAuth 동의 화면 구성, 테스트 사용자에 본인 계정 추가
3. OAuth 클라이언트 ID(Android) 생성: 패키지 이름 com.mdkdw1.ytprivateuploader, SHA-1 지문 등록
