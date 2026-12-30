# yt-private-uploader 서버 자동 업로더 (oravm2)

Google Drive 지정 폴더(또는 MyDrive 루트)의 **아직 올리지 않은** `.mkv` / `.mp4` 영상을 찾아
YouTube Data API v3로 **비공개(private)** 업로드하는 헤드리스 서버용 스크립트입니다.

## 동작 규칙 (엄격)

- **인공적인 개수 제한 없음** (`MAX_PER_CYCLE = 0`). 대기 중인 영상이 있는 한 계속 업로드하며,
  YouTube가 실제로 `uploadLimitExceeded` / `quotaExceeded` / `dailyLimitExceeded` 를 돌려줄 때까지 시도합니다.
  (예전처럼 6개에서 끊고 싶으면 환경변수 `MAX_PER_CYCLE=6` 처럼 양의 정수를 주면 그 개수에서 멈춥니다.)
- YouTube가 `quotaExceeded` / `uploadLimitExceeded` / `dailyLimitExceeded` 를 돌려주면
  즉시 `cooldown_until = now + 24h`, `batch_count = 0` 을 저장하고 중단.
  (양수 `MAX_PER_CYCLE` 상한에 도달해 멈추는 경우에도 동일하게 24시간 쿨다운)
- `now < cooldown_until` 이면 Drive/YouTube API를 **단 1회도 호출하지 않고**
  남은 시간만 출력 후 `exit 0`. (1시간마다 도는 timer가 쿨다운 중에는 아무것도 하지 않음)
- `invalid_grant` 등 토큰 취소/만료 오류 → `auth_required = True` 저장 후 즉시 중단.
  재인증(`--auth`) 전까지 API 미호출.
- `state.json` 은 임시파일 → `fsync` → `os.replace` 로 원자적 저장.
- 업로드는 `privacyStatus: "private"`, `selfDeclaredMadeForKids: false`, 8MB resumable chunk.
- **중복 건너뛰기**: 이미 업로드한 파일 ID는 물론, `state.json`의 `uploaded` 기록과 **이름·크기가 같은** 새 파일(다른 파일 ID)도 다운로드·업로드 없이 건너뜁니다. 같은 실행 안에서 같은 이름·크기의 파일이 둘 이상 보여도 첫 번째만 업로드합니다. (`[건너뜀] <name> (<size>B) — 이미 업로드된 동일 이름·크기 파일` 로그)
- Drive에서 받은 임시 파일은 `/tmp/yt_uploader` 에 1개씩 받고 업로드/오류 직후 `finally` 에서 삭제.

## 파일

| 파일 | 설명 |
|---|---|
| `uploader.py` | `--auth` / `--run` / `--status` CLI |
| `requirements.txt` | google-api-python-client, google-auth-oauthlib, google-auth-httplib2, google-auth |
| `yt-auto-uploader.service` | systemd oneshot 서비스 예시 |
| `yt-auto-uploader.timer` | 1시간마다 실행하는 timer 예시 |
| `test_uploader.py` | 단위 테스트 (google 패키지 없이 mock으로 실행 가능) |

**비밀 파일 — 절대 커밋 금지** (`.gitignore` 에 이미 포함): `client_secret.json`, `token.json`, `state.json`, `*.log`, `.venv/`, `.env`

## 설치 (oravm2)

```bash
# 1) 코드 배치 (예: /opt/yt-private-uploader)
sudo mkdir -p /opt/yt-private-uploader
sudo git clone https://github.com/mdkdw1-ui/yt-private-uploader.git /opt/yt-private-uploader
sudo chown -R "$USER":"$USER" /opt/yt-private-uploader
cd /opt/yt-private-uploader/server

# 2) 파이썬 가상환경 + 패키지
python3 -m venv .venv
. .venv/bin/activate
pip install -r requirements.txt

# 3) client_secret.json 배치
#    Google Cloud Console > API 및 서비스 > 사용자 인증 정보
#    > OAuth 클라이언트 ID 중 "데스크톱 클라이언트" JSON을 다운로드해
#    /opt/yt-private-uploader/server/client_secret.json 으로 복사
chmod 600 client_secret.json

# 4) OAuth 1회 인증 (헤드리스 SSH)
python3 uploader.py --auth
#    → 출력되는 Google 주소를 PC/폰 브라우저에서 열어 mdkdw1@gmail.com 으로 동의
#    → 브라우저가 http://localhost/?code=... 로 이동하면("연결을 거부했습니다" 여도 정상)
#      주소창의 URL 전체를 복사해 SSH 프롬프트에 붙여넣고 Enter
#    → token.json 이 저장됨 (chmod 600, auth_required 자동 해제)

# 5) 상태 확인 (API 호출 없음) / 수동 1회 실행
python3 uploader.py --status
python3 uploader.py --run
```

### 선택: 환경변수

`server/.env` 에 두면 systemd `EnvironmentFile` 로 읽습니다.

| 변수 | 기본값 | 설명 |
|---|---|---|
| `DRIVE_FOLDER_ID` | (비우면 MyDrive 루트) | 업로드할 Drive 폴더 ID |
| `YT_UPLOADER_STATE` | `server/state.json` | 상태 파일 경로 |
| `YT_UPLOADER_TOKEN` | `server/token.json` | OAuth 토큰 경로 |
| `YT_UPLOADER_CLIENT_SECRET` | `server/client_secret.json` | OAuth 클라이언트 JSON 경로 |
| `YT_UPLOADER_TMP` | `/tmp/yt_uploader` | 임시 다운로드 디렉터리 |
| `MAX_PER_CYCLE` | `0` (제한 없음) | 양의 정수면 한 배치에서 그 개수까지만 업로드하고 24시간 쿨다운. `0` 이하·미설정이면 제한 없이 YouTube 한도 오류까지 시도 |

## systemd timer 등록 (system)

```bash
sudo cp /opt/yt-private-uploader/server/yt-auto-uploader.service /etc/systemd/system/
sudo cp /opt/yt-private-uploader/server/yt-auto-uploader.timer /etc/systemd/system/
# 서비스 파일의 User=ubuntu, WorkingDirectory, ExecStart 경로를 실제 환경에 맞게 수정
sudo systemctl daemon-reload
sudo systemctl enable --now yt-auto-uploader.timer
systemctl list-timers | grep yt-auto-uploader
sudo systemctl start yt-auto-uploader.service   # 즉시 1회 테스트
journalctl -u yt-auto-uploader.service -n 50 --no-pager
```

### systemd user timer 로 돌리기 (sudo 없이)

```bash
mkdir -p ~/.config/systemd/user
cp uploader.py yt-auto-uploader.service yt-auto-uploader.timer ~/.config/systemd/user/ 2>/dev/null || true
# 위 system unit 에서 User= 줄을 지우고, WorkingDirectory/ExecStart 를 venv 경로로 수정
#   WorkingDirectory=/opt/yt-private-uploader/server
#   ExecStart=/opt/yt-private-uploader/server/.venv/bin/python uploader.py --run
systemctl --user daemon-reload
systemctl --user enable --now yt-auto-uploader.timer
loginctl enable-linger "$USER"     # 로그아웃 후에도 timer 유지
journalctl --user -u yt-auto-uploader.service -n 50 --no-pager
```

## state.json 설명

```json
{
  "uploaded": [
    {"id": "드라이브 파일 ID", "name": "150215 LA01.mkv", "size": 1234567890, "youtube_id": "유튜브 영상 ID", "uploaded_at": "2026-12-29T18:00:00+09:00"}
  ],
  "cooldown_until": 1767063600.0,
  "batch_count": 0,
  "auth_required": false,
  "last_error": ""
}
```

| 필드 | 의미 |
|---|---|
| `uploaded` | 이미 업로드한 Drive 파일 기록(중복 업로드 방지). 항목을 지우면 다음 실행에 다시 업로드 대상이 됨. `size`가 없는 예전 기록은 ID로만 건너뜀 |
| `cooldown_until` | epoch 초. 이 시각 전에는 Drive/YouTube API를 호출하지 않음 |
| `batch_count` | 현재 쿨다운 없는 배치에서 업로드한 개수. 기본(제한 없음)에서는 상한 없이 누적되며 YouTube 한도 오류 시 0으로 초기화. `MAX_PER_CYCLE` 양수 상한에 도달하면 즉시 24시간 쿨다운 |
| `auth_required` | true면 `--auth` 로 재인증하기 전까지 API 미호출 |
| `last_error` | 마지막 오류 요약 (`--status` 로 확인) |

## 문제 해결

- **`[인증 필요] invalid_grant`** — 토큰 취소/만료. `--auth` 재실행 후 `--status` 로 `auth_required: false` 확인.
- **`[쿨다운] ... quotaExceeded / uploadLimitExceeded`** — 하루 업로드 한도 소진. 24시간 뒤 자동 재개(timer가 알아서 확인).
- **`token.json이 없습니다`** — `--auth` 를 먼저 실행.
- **업로드할 영상이 없음** — `DRIVE_FOLDER_ID` 폴더에 `.mkv`/`.mp4` 가 있는지, `state.json`의 `uploaded` 에 이미 들어갔는지 확인.
- **다시 올리고 싶은 파일** — `state.json`의 `uploaded` 에서 해당 항목을 지우고 `--run`.
- **`--status` 읽는 법** — 제한 없음일 때는 `batch_count : 4 (제한 없음)`, `MAX_PER_CYCLE` 양수 상한일 때는 `batch_count : 4 / 6`.

## 테스트

```bash
cd server
python3 -m unittest -v test_uploader.py
```

google 패키지 없이도 mock으로 다음을 검증합니다: 기본 제한 없음에서 8개 연속 업로드(6개에서 멈추지 않음),
7번째에서 `uploadLimitExceeded` → 즉시 24시간 쿨다운·`batch_count = 0`, `quotaExceeded`/`dailyLimitExceeded`·Drive 목록/다운로드 중 한도 오류 → 24시간 쿨다운,
쿨다운 중 API 호출 0회, 양수 `max_per_cycle`/환경변수 `MAX_PER_CYCLE` 상한 동작, `--status` 제한 없음/상한 표시,
`invalid_grant` → `auth_required` 즉시 중단, `auth_required` 상태에서 API 0회, 이미 업로드한 파일·같은 이름·크기 건너뛰기, 임시 파일 삭제, 원자적 state 저장.
