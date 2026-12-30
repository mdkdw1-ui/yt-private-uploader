#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""yt-private-uploader — Google Drive → YouTube 비공개(private) 자동 업로더.

oravm2 같은 헤드리스 Linux 서버에서 systemd timer(1시간마다)로 실행하는 것을 전제로 한다.

규칙
----
* 인공적인 개수 제한은 두지 않는다 (MAX_PER_CYCLE=0). 남은 영상이 있는 한 계속
  업로드하며, YouTube가 실제로 uploadLimitExceeded / quotaExceeded / dailyLimitExceeded
  를 돌려줄 때까지 시도한다. 환경변수 ``MAX_PER_CYCLE`` 에 양의 정수를 넣으면 그 개수에서 멈춘다.
* YouTube가 quotaExceeded / uploadLimitExceeded 를 돌려주면
  즉시 ``cooldown_until = now + 24h``, ``batch_count = 0`` 을 원자적으로 저장하고 중단한다.
  (양수 MAX_PER_CYCLE 상한에 도달해 멈추는 경우에도 같다.)
* ``now < cooldown_until`` 이면 Drive/YouTube API를 **단 1회도 호출하지 않고**
  남은 시간만 출력한 뒤 exit 0 으로 끝낸다. (반복 찌르기 금지)
* 토큰이 취소·만료(invalid_grant)되면 ``auth_required = True`` 를 저장하고 즉시 중단한다.
  ``auth_required`` 가 참이면 ``--auth`` 로 재인증하기 전까지 API를 호출하지 않는다.

비밀 파일(client_secret.json, token.json, state.json)은 절대 커밋하지 않는다.
"""
from __future__ import annotations

import argparse
import io
import json
import os
import re
import sys
import tempfile
import time
from datetime import datetime, timedelta, timezone
from pathlib import Path
from urllib.parse import parse_qs, urlparse

BASE_DIR = Path(__file__).resolve().parent
DEFAULT_STATE_PATH = BASE_DIR / "state.json"
DEFAULT_TOKEN_PATH = BASE_DIR / "token.json"
DEFAULT_CLIENT_SECRET_PATH = BASE_DIR / "client_secret.json"
DEFAULT_TMP_DIR = Path("/tmp/yt_uploader")

MAX_PER_CYCLE = 0  # 0 이하 = 인공 제한 없음(YouTube 실제 한도까지 시도). 환경변수 MAX_PER_CYCLE 양수로 상한 지정
COOLDOWN_SECONDS = 24 * 60 * 60
CHUNK_SIZE = 8 * 1024 * 1024  # 8MB resumable chunk
VIDEO_EXTENSIONS = (".mkv", ".mp4")
KST = timezone(timedelta(hours=9))

SCOPES = [
    "https://www.googleapis.com/auth/youtube.upload",
    "https://www.googleapis.com/auth/drive.readonly",
]

# YouTube 업로드 한도/쿼터 소진 → 24시간 쿨다운
QUOTA_REASONS = ("uploadLimitExceeded", "quotaExceeded", "dailyLimitExceeded")
# 토큰 취소/만료 → 재인증 필요
AUTH_REASONS = ("invalid_grant", "unauthorized_client", "invalid_client")


class AuthRequiredError(Exception):
    """사용자 재인증(--auth)이 필요하다는 뜻."""


# --------------------------------------------------------------------------
# 상태(state.json) — 임시파일 → os.replace 로 원자적 저장
# --------------------------------------------------------------------------
def default_state() -> dict:
    return {
        "uploaded": [],
        "cooldown_until": 0.0,
        "batch_count": 0,
        "auth_required": False,
        "last_error": "",
    }


def load_state(path=DEFAULT_STATE_PATH) -> dict:
    state = default_state()
    p = Path(path)
    if p.exists():
        try:
            data = json.loads(p.read_text(encoding="utf-8"))
            if isinstance(data, dict):
                for key in state:
                    if key in data:
                        state[key] = data[key]
        except (OSError, ValueError) as exc:
            print(f"[경고] state.json을 읽지 못했습니다({exc}). 빈 상태로 시작합니다.", file=sys.stderr)
    if not isinstance(state.get("uploaded"), list):
        state["uploaded"] = []
    try:
        state["cooldown_until"] = float(state.get("cooldown_until") or 0)
    except (TypeError, ValueError):
        state["cooldown_until"] = 0.0
    try:
        state["batch_count"] = int(state.get("batch_count") or 0)
    except (TypeError, ValueError):
        state["batch_count"] = 0
    state["auth_required"] = bool(state.get("auth_required"))
    state["last_error"] = str(state.get("last_error") or "")
    return state


def save_state(path, state) -> None:
    """같은 디렉터리의 임시파일을 fsync 한 뒤 os.replace 로 원자적으로 교체한다."""
    p = Path(path)
    p.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(prefix=".state-", suffix=".tmp", dir=str(p.parent))
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            json.dump(state, fh, ensure_ascii=False, indent=2, sort_keys=True)
            fh.write("\n")
            fh.flush()
            os.fsync(fh.fileno())
        os.replace(tmp, p)
    except BaseException:
        try:
            os.unlink(tmp)
        except OSError:
            pass
        raise


def uploaded_ids(state: dict) -> set:
    ids = set()
    for item in state.get("uploaded", []):
        if isinstance(item, str):
            ids.add(item)
        elif isinstance(item, dict):
            for key in ("id", "file_id"):
                if item.get(key):
                    ids.add(item[key])
    return ids


def _parse_size(value):
    """Drive size(문자열/정수)를 0 이상의 int로. 없거나 해석 불가면 None."""
    if value is None or isinstance(value, bool):
        return None
    try:
        size = int(value)
    except (TypeError, ValueError):
        return None
    return size if size >= 0 else None


def uploaded_name_sizes(state: dict) -> set:
    """state[\"uploaded\"] 에서 (name, size) 쌍 집합. name·size 가 없는 예전 기록은 건너뛴다."""
    pairs = set()
    for item in state.get("uploaded", []):
        if not isinstance(item, dict):
            continue
        name = item.get("name")
        size = _parse_size(item.get("size"))
        if isinstance(name, str) and name and size is not None:
            pairs.add((name, size))
    return pairs


# --------------------------------------------------------------------------
# 표시용 도우미
# --------------------------------------------------------------------------
def fmt_time(ts) -> str:
    if not ts:
        return "-"
    return datetime.fromtimestamp(float(ts), KST).strftime("%Y-%m-%d %H:%M:%S KST")


def _iso_time(ts) -> str:
    return datetime.fromtimestamp(float(ts), KST).isoformat(timespec="seconds")


def fmt_remaining(seconds) -> str:
    seconds = max(0, int(seconds))
    h, rem = divmod(seconds, 3600)
    m, s = divmod(rem, 60)
    if h:
        return f"{h}시간 {m}분 {s}초"
    if m:
        return f"{m}분 {s}초"
    return f"{s}초"


def resolve_max_per_cycle(value=None) -> int:
    """max_per_cycle 해석. 0 이하면 인공 제한 없음(YouTube 한도까지 시도).

    value 가 None 이면 환경변수 MAX_PER_CYCLE → 모듈 기본값 MAX_PER_CYCLE 순으로 읽는다.
    """
    if value is None:
        raw = os.environ.get("MAX_PER_CYCLE")
        if raw is not None and str(raw).strip() != "":
            try:
                return int(str(raw).strip())
            except ValueError:
                print(
                    f"[경고] 환경변수 MAX_PER_CYCLE={raw!r} 을(를) 정수로 읽지 못해 "
                    f"기본값({MAX_PER_CYCLE})을 사용합니다.",
                    file=sys.stderr,
                )
        return int(MAX_PER_CYCLE)
    try:
        return int(value)
    except (TypeError, ValueError):
        print(
            f"[경고] max_per_cycle={value!r} 을(를) 정수로 읽지 못해 "
            f"기본값({MAX_PER_CYCLE})을 사용합니다.",
            file=sys.stderr,
        )
        return int(MAX_PER_CYCLE)


def batch_progress_label(count, max_per_cycle) -> str:
    """완료 로그용 진행 표시. 제한 없음이면 '이번 배치 5개 (한도까지)'."""
    count = int(count)
    max_per_cycle = int(max_per_cycle)
    if max_per_cycle <= 0:
        return f"이번 배치 {count}개 (한도까지)"
    return f"이번 배치 {count}/{max_per_cycle}"


# --------------------------------------------------------------------------
# 오류 분류
# --------------------------------------------------------------------------
def error_text(exc: BaseException) -> str:
    parts = [f"{type(exc).__name__}: {exc}"]
    content = getattr(exc, "content", None)
    if isinstance(content, bytes):
        parts.append(content.decode("utf-8", "replace"))
    elif isinstance(content, str):
        parts.append(content)
    resp = getattr(exc, "resp", None)
    if resp is not None:
        status = getattr(resp, "status", None)
        if status is not None:
            parts.append(f"status={status}")
    return " ".join(p for p in parts if p)


def classify_error(exc: BaseException) -> str:
    """'invalid_grant' | 'uploadLimitExceeded' | 'quotaExceeded' | ... | 'other'."""
    if isinstance(exc, AuthRequiredError):
        return "invalid_grant"
    text = error_text(exc)
    for reason in AUTH_REASONS:
        if reason in text:
            return reason
    for reason in QUOTA_REASONS:
        if reason in text:
            return reason
    return "other"


# --------------------------------------------------------------------------
# Google API (필요할 때만 import — 단위 테스트는 google 패키지 없이 동작)
# --------------------------------------------------------------------------
def build_services(token_path=DEFAULT_TOKEN_PATH, client_secret_path=None):
    from google.auth.transport.requests import Request
    from google.oauth2.credentials import Credentials
    from googleapiclient.discovery import build

    token_path = Path(token_path)
    if not token_path.exists():
        raise AuthRequiredError(f"token.json이 없습니다: {token_path} (먼저 --auth 실행)")

    creds = Credentials.from_authorized_user_file(str(token_path))
    if not creds.valid:
        if creds.expired and creds.refresh_token:
            creds.refresh(Request())  # 실패 시 RefreshError(invalid_grant) 발생
            token_path.write_text(creds.to_json(), encoding="utf-8")
            try:
                os.chmod(token_path, 0o600)
            except OSError:
                pass
        else:
            raise AuthRequiredError("저장된 토큰이 유효하지 않습니다. --auth 로 다시 인증하세요.")

    drive = build("drive", "v3", credentials=creds, cache_discovery=False)
    youtube = build("youtube", "v3", credentials=creds, cache_discovery=False)
    return drive, youtube


def list_drive_videos(drive, folder_id=None) -> list:
    """Drive 폴더(비우면 MyDrive 루트)의 .mkv/.mp4 파일 목록(오래된 순)."""
    parent = (folder_id or "").strip() or "root"
    safe_parent = parent.replace("\\", "\\\\").replace("'", "\\'")
    query = f"'{safe_parent}' in parents and trashed = false"
    files = []
    page_token = None
    while True:
        resp = (
            drive.files()
            .list(
                q=query,
                fields="nextPageToken, files(id,name,size,mimeType,modifiedTime)",
                pageSize=1000,
                pageToken=page_token,
                supportsAllDrives=True,
                includeItemsFromAllDrives=True,
            )
            .execute()
        )
        files.extend(resp.get("files", []))
        page_token = resp.get("nextPageToken")
        if not page_token:
            break
    videos = [
        f for f in files
        if str(f.get("name", "")).lower().endswith(VIDEO_EXTENSIONS)
    ]
    videos.sort(key=lambda f: (f.get("modifiedTime") or "", f.get("name") or ""))
    return videos


def download_drive_file(drive, file_id, dest_path, chunksize=CHUNK_SIZE) -> Path:
    from googleapiclient.http import MediaIoBaseDownload

    dest_path = Path(dest_path)
    dest_path.parent.mkdir(parents=True, exist_ok=True)
    request = drive.files().get_media(fileId=file_id)
    with io.FileIO(str(dest_path), "wb") as fh:
        downloader = MediaIoBaseDownload(fh, request, chunksize=chunksize)
        done = False
        while not done:
            _status, done = downloader.next_chunk()
    return dest_path


def upload_to_youtube(youtube, file_path, title=None, description=None) -> str:
    """YouTube Data API v3 videos().insert — 항상 비공개(private), 8MB resumable."""
    from googleapiclient.http import MediaFileUpload

    file_path = Path(file_path)
    title = (title or file_path.stem or "video")[:100]
    if description is None:
        description = f"Drive에서 자동 업로드한 비공개 영상 ({file_path.name})"
    body = {
        "snippet": {
            "title": title,
            "description": description,
            "categoryId": "22",
        },
        "status": {
            "privacyStatus": "private",
            "selfDeclaredMadeForKids": False,
        },
    }
    media = MediaFileUpload(str(file_path), chunksize=CHUNK_SIZE, resumable=True)
    request = youtube.videos().insert(part="snippet,status", body=body, media_body=media)
    response = None
    while response is None:
        status, response = request.next_chunk()
        if status:
            print(f"    업로드 진행 {int(status.progress() * 100)}%", flush=True)
    video_id = response.get("id") if isinstance(response, dict) else None
    if not video_id:
        raise RuntimeError(f"YouTube 업로드 응답에 영상 ID가 없습니다: {response!r}")
    return video_id


# --------------------------------------------------------------------------
# 핵심 로직
# --------------------------------------------------------------------------
def _handle_error(state_path, state, exc, now, cooldown_seconds) -> int:
    reason = classify_error(exc)
    detail = error_text(exc)
    if reason in AUTH_REASONS:
        state["auth_required"] = True
        state["last_error"] = f"auth_required({reason}): {detail[:500]}"
        save_state(state_path, state)
        print(f"[인증 필요] {reason}: 토큰이 취소/만료되었습니다. 즉시 중단하고 auth_required=True 를 저장했습니다.")
        print("  API 호출을 멈춥니다. 서버에서 `python3 uploader.py --auth` 로 재인증하세요.")
        return 0
    if reason in QUOTA_REASONS:
        state["cooldown_until"] = now + cooldown_seconds
        state["batch_count"] = 0
        state["last_error"] = f"quota({reason}): {detail[:500]}"
        save_state(state_path, state)
        print(f"[쿨다운] YouTube 오류 {reason} → {fmt_time(state['cooldown_until'])} 까지 {cooldown_seconds // 3600}시간 대기합니다.")
        print("  이 동안은 어떤 실행도 Drive/YouTube API를 호출하지 않습니다.")
        return 0
    state["last_error"] = f"{type(exc).__name__}: {detail[:500]}"
    save_state(state_path, state)
    print(f"[오류] {type(exc).__name__}: {detail[:500]}")
    return 1


def _safe_tmp_name(name: str, file_id: str) -> str:
    base = Path(name or file_id).name
    base = re.sub(r"[^0-9A-Za-z가-힣._-]", "_", base).strip(".") or file_id
    stem, dot, ext = base.rpartition(".")
    if not dot:
        stem, ext = base, ""
    if len(stem) > 120:
        stem = stem[:120]
    ext = ("." + ext) if ext else ""
    return f"{file_id[:8]}_{stem}{ext}"


def run_cycle(
    state_path=DEFAULT_STATE_PATH,
    token_path=DEFAULT_TOKEN_PATH,
    client_secret_path=DEFAULT_CLIENT_SECRET_PATH,
    folder_id=None,
    tmp_dir=DEFAULT_TMP_DIR,
    now_fn=time.time,
    build_services_fn=None,
    max_per_cycle=None,
    cooldown_seconds=COOLDOWN_SECONDS,
) -> int:
    """1회 스캔·업로드 사이클. 반환값이 프로세스 exit code.

    max_per_cycle 이 None 이면 환경변수 MAX_PER_CYCLE → 기본값(0=제한 없음)을 사용한다.
    0 이하이면 인공 상한 없이 남은 영상을 모두 시도하고, YouTube가 한도 오류를
    돌려주는 순간 24시간 쿨다운을 걸고 중단한다.
    """
    build_services_fn = build_services_fn or build_services
    max_per_cycle = resolve_max_per_cycle(max_per_cycle)
    unlimited = max_per_cycle <= 0
    state = load_state(state_path)
    now = float(now_fn())

    # 1) 재인증 필요 → API 0회
    if state.get("auth_required"):
        print("[인증 필요] auth_required=True — API를 호출하지 않고 종료합니다.")
        print("  해결: 서버에서 `python3 uploader.py --auth` 를 실행해 다시 인증하세요.")
        return 0

    # 2) 쿨다운 중 → API 0회, 남은 시간만 출력, exit 0
    cooldown_until = float(state.get("cooldown_until") or 0)
    if now < cooldown_until:
        print(f"[쿨다운] {fmt_time(cooldown_until)} 까지 대기 중 — 남은 시간: {fmt_remaining(cooldown_until - now)}")
        print("  쿨다운 중에는 Drive/YouTube API를 호출하지 않고 종료합니다. (exit 0)")
        return 0

    # 쿨다운이 끝났으면 기록만 지운다
    if cooldown_until:
        state["cooldown_until"] = 0.0
        save_state(state_path, state)

    batch_count = int(state.get("batch_count") or 0)
    if not unlimited and batch_count >= max_per_cycle:
        state["cooldown_until"] = now + cooldown_seconds
        state["batch_count"] = 0
        save_state(state_path, state)
        print(f"[쿨다운] 이전 배치에서 {max_per_cycle}개 완료 → {fmt_time(state['cooldown_until'])} 까지 대기합니다.")
        return 0

    # 3) 인증/서비스 준비
    try:
        drive, youtube = build_services_fn(token_path, client_secret_path)
    except Exception as exc:
        return _handle_error(state_path, state, exc, now, cooldown_seconds)

    # 4) Drive 목록 조회
    try:
        files = list_drive_videos(drive, folder_id)
    except Exception as exc:
        return _handle_error(state_path, state, exc, now, cooldown_seconds)

    done_ids = uploaded_ids(state)
    done_name_sizes = uploaded_name_sizes(state)
    pending = [f for f in files if f.get("id") and f["id"] not in done_ids]

    if not pending:
        state["last_error"] = ""
        save_state(state_path, state)
        print(f"[완료] 새로 업로드할 영상이 없습니다. (Drive 영상 {len(files)}개, 이미 업로드 {len(done_ids)}개)")
        return 0

    tmp_dir = Path(tmp_dir)
    tmp_dir.mkdir(parents=True, exist_ok=True)
    uploaded_now = 0

    for f in pending:
        if not unlimited and int(state.get("batch_count") or 0) >= max_per_cycle:
            state["cooldown_until"] = float(now_fn()) + cooldown_seconds
            state["batch_count"] = 0
            save_state(state_path, state)
            print(f"[쿨다운] {max_per_cycle}개 완료 → {fmt_time(state['cooldown_until'])} 까지 대기합니다.")
            return 0

        file_id = f["id"]
        name = f.get("name") or file_id
        listed_size = _parse_size(f.get("size"))
        if listed_size is not None and (name, listed_size) in done_name_sizes:
            print(f"[건너뜀] {name} ({listed_size}B) — 이미 업로드된 동일 이름·크기 파일")
            continue
        dest = tmp_dir / _safe_tmp_name(name, file_id)
        print(f"[업로드] {name} ({file_id})")
        try:
            print("    Drive 다운로드 시작...", flush=True)
            download_drive_file(drive, file_id, dest)
            size = dest.stat().st_size if dest.exists() else 0
            print(f"    다운로드 완료 ({size} bytes). YouTube 비공개 업로드 시작...", flush=True)
            video_id = upload_to_youtube(youtube, dest, title=Path(name).stem or name)
        except Exception as exc:
            return _handle_error(state_path, state, exc, float(now_fn()), cooldown_seconds)
        else:
            record_size = listed_size if listed_size is not None else size
            state["uploaded"].append(
                {
                    "id": file_id,
                    "name": name,
                    "size": record_size,
                    "youtube_id": video_id,
                    "uploaded_at": _iso_time(now_fn()),
                }
            )
            done_name_sizes.add((name, record_size))
            state["batch_count"] = int(state.get("batch_count") or 0) + 1
            state["last_error"] = ""
            save_state(state_path, state)
            uploaded_now += 1
            print(
                f"    완료: {name} → YouTube {video_id} (비공개) "
                f"[{batch_progress_label(state['batch_count'], max_per_cycle)}]",
                flush=True,
            )
            if not unlimited and state["batch_count"] >= max_per_cycle:
                state["cooldown_until"] = float(now_fn()) + cooldown_seconds
                state["batch_count"] = 0
                save_state(state_path, state)
                print(
                    f"[쿨다운] {max_per_cycle}개 업로드 완료 → {fmt_time(state['cooldown_until'])} 까지 "
                    f"{cooldown_seconds // 3600}시간 대기합니다. (중간 실행해도 API를 호출하지 않습니다.)"
                )
                return 0
        finally:
            try:
                if dest.exists():
                    dest.unlink()
            except OSError as exc:
                print(f"    [경고] 임시파일 삭제 실패: {dest} ({exc})", file=sys.stderr)

    print(f"[완료] 이번 실행에서 {uploaded_now}개 업로드. (누적 {len(state['uploaded'])}개)")
    return 0


# --------------------------------------------------------------------------
# CLI: --auth / --status
# --------------------------------------------------------------------------
def extract_code(pasted_url: str):
    """주소창의 URL(또는 authorization code)에서 code를 꺼낸다. (code, error)."""
    pasted_url = (pasted_url or "").strip()
    if not pasted_url:
        return None, "empty"
    parsed = urlparse(pasted_url)
    qs = parse_qs(parsed.query)
    if qs.get("error"):
        return None, qs["error"][0]
    code = qs.get("code", [None])[0]
    if not code and "code=" in pasted_url:
        code = pasted_url.split("code=", 1)[1].split("&", 1)[0]
    if not code and "://" not in pasted_url and " " not in pasted_url:
        code = pasted_url
    return code or None, None


def cmd_auth(
    client_secret_path=DEFAULT_CLIENT_SECRET_PATH,
    token_path=DEFAULT_TOKEN_PATH,
    state_path=DEFAULT_STATE_PATH,
    input_fn=input,
) -> int:
    """헤드리스 SSH용 OAuth 1회 인증 — URL 출력 후 리다이렉트 URL을 붙여넣어 토큰 저장."""
    # include_granted_scopes 로 기존 허용 스코프(drive.file, email 등)가 함께 돌아와도
    # oauthlib 의 "Scope has changed" 경고로 토큰 교환이 실패하지 않게 한다.
    os.environ.setdefault("OAUTHLIB_RELAX_TOKEN_SCOPE", "1")
    client_secret_path = Path(client_secret_path)
    if not client_secret_path.exists():
        print(f"[오류] client_secret.json이 없습니다: {client_secret_path}", file=sys.stderr)
        print(
            "  Google Cloud Console > 사용자 인증 정보 > OAuth 클라이언트 ID(데스크톱 앱) JSON을 "
            "다운로드해 이 경로에 두세요.",
            file=sys.stderr,
        )
        return 2
    try:
        from google_auth_oauthlib.flow import InstalledAppFlow
    except ImportError:
        print("[오류] 필요한 패키지가 없습니다. `pip install -r requirements.txt` 먼저 실행하세요.", file=sys.stderr)
        return 2

    flow = InstalledAppFlow.from_client_secrets_file(str(client_secret_path), SCOPES)
    flow.redirect_uri = "http://localhost"
    auth_url, _state = flow.authorization_url(
        access_type="offline",
        prompt="consent",
        include_granted_scopes="true",
    )
    print("=" * 72)
    print("1) 아래 주소를 브라우저에서 열어 Google 계정(mdkdw1@gmail.com)으로 로그인·동의하세요.")
    print("   (헤드리스 SSH 서버여도 PC/폰 브라우저에서 열면 됩니다.)")
    print()
    print(auth_url)
    print()
    print("2) 동의 후 브라우저가 http://localhost/?code=... 로 이동합니다.")
    print("   '연결을 거부했습니다' 화면이 떠도 정상이며, 주소창의 URL 전체를 복사하면 됩니다.")
    print("=" * 72)
    try:
        pasted = input_fn("주소창의 URL 전체를 붙여넣고 Enter: ")
    except EOFError:
        pasted = ""
    if not (pasted or "").strip():
        print("[오류] 입력이 비어 있습니다. 주소창의 URL 전체를 붙여넣어야 합니다.", file=sys.stderr)
        return 2
    code, error = extract_code(pasted)
    if error:
        print(f"[오류] 인증 URL에 error={error} 가 있습니다. 동의를 다시 진행하세요.", file=sys.stderr)
        return 2
    if not code:
        print("[오류] 입력에서 code= 값을 찾지 못했습니다.", file=sys.stderr)
        return 2
    try:
        flow.fetch_token(code=code)
    except Exception as exc:
        print(f"[오류] 토큰 교환 실패: {type(exc).__name__}: {exc}", file=sys.stderr)
        return 1

    token_path = Path(token_path)
    token_path.parent.mkdir(parents=True, exist_ok=True)
    token_path.write_text(flow.credentials.to_json(), encoding="utf-8")
    try:
        os.chmod(token_path, 0o600)
    except OSError:
        pass

    state = load_state(state_path)
    state["auth_required"] = False
    state["last_error"] = ""
    save_state(state_path, state)

    print(f"[완료] 토큰을 저장했습니다: {token_path}")
    print("  이제 `--status` 로 상태를 확인하거나 `--run` / systemd timer 를 실행하세요.")
    return 0


def cmd_status(state_path=DEFAULT_STATE_PATH, now_fn=time.time, max_per_cycle=None) -> int:
    """현재 상태 출력 — API 호출 없음."""
    max_per_cycle = resolve_max_per_cycle(max_per_cycle)
    state = load_state(state_path)
    now = float(now_fn())
    cooldown_until = float(state.get("cooldown_until") or 0)
    on_cooldown = now < cooldown_until
    uploaded = state.get("uploaded", [])
    print("=== yt-private-uploader 상태 ===")
    print(f"state.json      : {state_path}")
    print(f"현재 시각        : {fmt_time(now)}")
    print(f"cooldown_until  : {fmt_time(cooldown_until) if cooldown_until else '없음'}")
    if on_cooldown:
        print(f"쿨다운          : 진행 중 — 남은 시간 {fmt_remaining(cooldown_until - now)} (이 동안 API 호출 0회)")
    elif state.get("auth_required"):
        print("쿨다운          : 없음 (단, auth_required=True 라 API 미호출)")
    else:
        print("쿨다운          : 없음 — 다음 --run 에서 업로드 가능")
    batch_count = int(state.get("batch_count") or 0)
    if max_per_cycle <= 0:
        print(f"batch_count     : {batch_count} (제한 없음)")
        print("max_per_cycle   : 제한 없음 (한도까지 시도)")
    else:
        print(f"batch_count     : {batch_count} / {max_per_cycle}")
        print(f"max_per_cycle   : {max_per_cycle}개 (도달 시 24시간 쿨다운)")
    print(f"uploaded        : {len(uploaded)}건")
    print(f"auth_required   : {bool(state.get('auth_required'))}")
    if state.get("auth_required"):
        print("  -> `python3 uploader.py --auth` 로 재인증이 필요합니다. 재인증 전까지 API를 호출하지 않습니다.")
    print(f"last_error      : {state.get('last_error') or '-'}")
    return 0


def parse_args(argv=None):
    p = argparse.ArgumentParser(description="Google Drive → YouTube 비공개(private) 자동 업로더")
    g = p.add_mutually_exclusive_group(required=True)
    g.add_argument("--auth", action="store_true", help="OAuth 1회 인증 (헤드리스 SSH용 URL 붙여넣기)")
    g.add_argument("--run", action="store_true", help="1회 스캔·업로드 실행 (쿨다운 중이면 API 미호출)")
    g.add_argument("--status", action="store_true", help="현재 상태 출력 (API 미호출)")
    p.add_argument("--state", default=os.environ.get("YT_UPLOADER_STATE", str(DEFAULT_STATE_PATH)))
    p.add_argument("--token", default=os.environ.get("YT_UPLOADER_TOKEN", str(DEFAULT_TOKEN_PATH)))
    p.add_argument(
        "--client-secret",
        default=os.environ.get("YT_UPLOADER_CLIENT_SECRET", str(DEFAULT_CLIENT_SECRET_PATH)),
    )
    p.add_argument("--tmp-dir", default=os.environ.get("YT_UPLOADER_TMP", str(DEFAULT_TMP_DIR)))
    p.add_argument(
        "--folder",
        default=os.environ.get("DRIVE_FOLDER_ID", ""),
        help="Drive 폴더 ID (비우면 MyDrive 루트)",
    )
    return p.parse_args(argv)


def main(argv=None) -> int:
    args = parse_args(argv)
    if args.auth:
        return cmd_auth(args.client_secret, args.token, args.state)
    if args.status:
        return cmd_status(args.state)
    return run_cycle(
        state_path=args.state,
        token_path=args.token,
        client_secret_path=args.client_secret,
        folder_id=args.folder or None,
        tmp_dir=args.tmp_dir,
    )


if __name__ == "__main__":
    sys.exit(main())
