#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""test_uploader.py — google 패키지 없이 mock으로 uploader.py 규칙을 검증한다.

실행: cd server && python3 -m unittest -v test_uploader.py
"""
from __future__ import annotations

import io
import json
import os
import sys
import tempfile
import types
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
import uploader  # noqa: E402

NOW = 1_797_000_000.0  # 2026-12-... 임의 고정 epoch
DAY = 24 * 60 * 60


class FakeApiError(Exception):
    """googleapiclient.errors.HttpError / google.auth RefreshError 유사 객체."""

    def __init__(self, msg, content=None, status=403):
        super().__init__(msg)
        self.content = content if content is not None else msg
        self.resp = types.SimpleNamespace(status=status)


def drive_file(i, name=None, mtime=None, size="123456"):
    return {
        "id": f"id{i:02d}",
        "name": name or f"video{i:02d}.mkv",
        "size": size,
        "mimeType": "video/x-matroska",
        "modifiedTime": mtime or f"2026-12-01T00:00:{i:02d}.000Z",
    }


class UploaderTestCase(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="ytup-test-")
        self.tmp = Path(self._tmp.name)
        self.state_path = self.tmp / "state.json"
        self.token_path = self.tmp / "token.json"
        self.tmp_dir = self.tmp / "work"
        self.api_calls = {}
        self.last_out = ""
        # 테스트 환경의 MAX_PER_CYCLE 환경변수가 끼어들지 않게 비운다.
        self._env = mock.patch.dict(os.environ, {}, clear=False)
        self._env.start()
        os.environ.pop("MAX_PER_CYCLE", None)

    def tearDown(self):
        self._env.stop()
        self._tmp.cleanup()

    # -- helpers -----------------------------------------------------------
    def _save(self, state):
        uploader.save_state(self.state_path, state)

    def _load(self):
        return json.loads(self.state_path.read_text(encoding="utf-8"))

    def _run(
        self,
        files,
        upload_fn=None,
        download_fn=None,
        list_exc=None,
        build_fn=None,
        now=NOW,
        folder=None,
        max_per_cycle=None,
    ):
        self.api_calls = {"build": 0, "list": 0, "download": 0, "upload": 0}

        def fake_build(token, secret):
            self.api_calls["build"] += 1
            if build_fn:
                return build_fn(token, secret)
            return object(), object()

        def fake_list(drive, folder_id=None):
            self.api_calls["list"] += 1
            if list_exc:
                raise list_exc
            src = files() if callable(files) else files
            return [dict(f) for f in src]

        def fake_download(drive, fid, dest):
            self.api_calls["download"] += 1
            if download_fn:
                return download_fn(drive, fid, dest)
            dest = Path(dest)
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(b"fake-video-" + fid.encode())
            return dest

        def fake_upload(youtube, path, title=None, description=None):
            self.api_calls["upload"] += 1
            if upload_fn:
                return upload_fn(youtube, path, title, description)
            return "yt-" + Path(path).stem[:12]

        out = io.StringIO()
        with mock.patch.object(uploader, "build_services", side_effect=fake_build), \
                mock.patch.object(uploader, "list_drive_videos", side_effect=fake_list), \
                mock.patch.object(uploader, "download_drive_file", side_effect=fake_download), \
                mock.patch.object(uploader, "upload_to_youtube", side_effect=fake_upload), \
                redirect_stdout(out):
            rc = uploader.run_cycle(
                state_path=self.state_path,
                token_path=self.token_path,
                client_secret_path=self.tmp / "client_secret.json",
                folder_id=folder,
                tmp_dir=self.tmp_dir,
                now_fn=lambda: now,
                max_per_cycle=max_per_cycle,
            )
        self.last_out = out.getvalue()
        return rc

    # -- tests -------------------------------------------------------------
    def test_default_unlimited_uploads_eight_without_stopping_at_six(self):
        # 기본값(MAX_PER_CYCLE=0)은 인공 제한 없음 — 6개에서 멈추지 않고 8개를 모두 올린다.
        files = [drive_file(i) for i in range(8)]
        rc = self._run(files, now=NOW)
        self.assertEqual(rc, 0)
        st = self._load()
        self.assertEqual(len(st["uploaded"]), 8)
        self.assertEqual(self.api_calls["upload"], 8)
        self.assertEqual(self.api_calls["download"], 8)
        self.assertEqual(st["cooldown_until"], 0.0)  # 한도 오류 없이 남은 파일을 다 올렸으므로 쿨다운 없음
        self.assertEqual(st["batch_count"], 8)
        self.assertEqual(st["last_error"], "")
        self.assertEqual([u["id"] for u in st["uploaded"]], [f"id{i:02d}" for i in range(8)])
        self.assertEqual(st["uploaded"][0]["youtube_id"][:3], "yt-")
        self.assertNotIn("[쿨다운]", self.last_out)
        self.assertIn("[이번 배치 1개 (한도까지)]", self.last_out)
        self.assertIn("[이번 배치 8개 (한도까지)]", self.last_out)
        self.assertNotIn("/0]", self.last_out)
        self.assertIn("이번 실행에서 8개 업로드", self.last_out)
        # 임시 파일은 전부 삭제됨
        self.assertEqual(list(self.tmp_dir.glob("*")), [])

    def test_cooldown_skips_every_api_call(self):
        self._save({
            "uploaded": [{"id": "id00", "name": "video00.mkv", "youtube_id": "yt-0"}],
            "cooldown_until": NOW + 5000,
            "batch_count": 0,
            "auth_required": False,
            "last_error": "",
        })
        rc = self._run([drive_file(1)], now=NOW)
        self.assertEqual(rc, 0)
        self.assertEqual(self.api_calls, {"build": 0, "list": 0, "download": 0, "upload": 0})
        st = self._load()
        self.assertEqual(st["cooldown_until"], NOW + 5000)
        self.assertEqual(len(st["uploaded"]), 1)
        self.assertIn("쿨다운", self.last_out)
        self.assertIn("남은 시간", self.last_out)

    def test_quota_exceeded_triggers_24h_cooldown(self):
        def upload_fn(*_a):
            raise FakeApiError(
                "HttpError 403",
                content=json.dumps({"error": {"errors": [{"reason": "quotaExceeded"}]}}),
            )

        rc = self._run([drive_file(0), drive_file(1)], upload_fn=upload_fn, now=NOW)
        self.assertEqual(rc, 0)
        self.assertEqual(self.api_calls["upload"], 1)
        st = self._load()
        self.assertEqual(st["cooldown_until"], NOW + DAY)
        self.assertEqual(st["batch_count"], 0)
        self.assertEqual(st["uploaded"], [])
        self.assertIn("quotaExceeded", st["last_error"])
        self.assertFalse(st["auth_required"])
        self.assertEqual(list(self.tmp_dir.glob("*")), [])

    def test_upload_limit_exceeded_mid_batch_triggers_cooldown(self):
        calls = {"n": 0}

        def upload_fn(*_a):
            calls["n"] += 1
            if calls["n"] == 3:
                raise FakeApiError(
                    "HttpError 400",
                    content=json.dumps({"error": {"errors": [{"reason": "uploadLimitExceeded"}]}}),
                    status=400,
                )
            return f"yt-{calls['n']}"

        rc = self._run([drive_file(i) for i in range(5)], upload_fn=upload_fn, now=NOW)
        self.assertEqual(rc, 0)
        st = self._load()
        self.assertEqual(len(st["uploaded"]), 2)
        self.assertEqual(st["cooldown_until"], NOW + DAY)
        self.assertEqual(st["batch_count"], 0)
        self.assertIn("uploadLimitExceeded", st["last_error"])
        self.assertEqual(list(self.tmp_dir.glob("*")), [])

    def test_invalid_grant_sets_auth_required_and_stops(self):
        def upload_fn(*_a):
            raise FakeApiError("invalid_grant: Token has been expired or revoked.", status=400)

        rc = self._run([drive_file(0), drive_file(1)], upload_fn=upload_fn, now=NOW)
        self.assertEqual(rc, 0)
        st = self._load()
        self.assertTrue(st["auth_required"])
        self.assertEqual(st["cooldown_until"], 0.0)
        self.assertEqual(st["uploaded"], [])
        self.assertIn("invalid_grant", st["last_error"])
        self.assertEqual(self.api_calls["upload"], 1)  # 즉시 중단
        self.assertIn("인증 필요", self.last_out)

        # auth_required=True 상태에서는 어떤 API도 호출하지 않는다
        rc2 = self._run([drive_file(0)], now=NOW + 10)
        self.assertEqual(rc2, 0)
        self.assertEqual(self.api_calls, {"build": 0, "list": 0, "download": 0, "upload": 0})
        self.assertIn("인증 필요", self.last_out)

    def test_invalid_grant_during_service_build_sets_auth_required(self):
        def build_fn(*_a):
            raise FakeApiError("invalid_grant: Token has been revoked.", status=400)

        rc = self._run([drive_file(0)], build_fn=build_fn, now=NOW)
        self.assertEqual(rc, 0)
        st = self._load()
        self.assertTrue(st["auth_required"])
        self.assertEqual(st["cooldown_until"], 0.0)
        self.assertEqual(self.api_calls["list"], 0)
        self.assertEqual(self.api_calls["upload"], 0)

    def test_auth_required_flag_blocks_all_api_calls(self):
        self._save({
            "uploaded": [],
            "cooldown_until": 0.0,
            "batch_count": 0,
            "auth_required": True,
            "last_error": "auth_required(invalid_grant): ...",
        })
        rc = self._run([drive_file(0)], now=NOW)
        self.assertEqual(rc, 0)
        self.assertEqual(self.api_calls, {"build": 0, "list": 0, "download": 0, "upload": 0})
        self.assertIn("--auth", self.last_out)

    def test_positive_max_per_cycle_cap_still_works_when_passed(self):
        # 양수 max_per_cycle 을 명시하면 예전처럼 그 개수에서 멈추고 24시간 쿨다운.
        files = [drive_file(i) for i in range(8)]  # 8개 중 6개만
        rc = self._run(files, now=NOW, max_per_cycle=6)
        self.assertEqual(rc, 0)
        st = self._load()
        self.assertEqual(len(st["uploaded"]), 6)
        self.assertEqual(self.api_calls["upload"], 6)
        self.assertEqual(self.api_calls["download"], 6)
        self.assertEqual(st["cooldown_until"], NOW + DAY)
        self.assertEqual(st["batch_count"], 0)
        self.assertEqual(st["last_error"], "")
        self.assertEqual([u["id"] for u in st["uploaded"]], [f"id{i:02d}" for i in range(6)])
        self.assertEqual(st["uploaded"][0]["youtube_id"][:3], "yt-")
        self.assertIn("[이번 배치 6/6]", self.last_out)
        self.assertIn("[쿨다운] 6개 업로드 완료", self.last_out)
        # 임시 파일은 전부 삭제됨
        self.assertEqual(list(self.tmp_dir.glob("*")), [])

        # 쿨다운 중 재실행 → API 0회
        rc2 = self._run(files, now=NOW + 10, max_per_cycle=6)
        self.assertEqual(rc2, 0)
        self.assertEqual(self.api_calls, {"build": 0, "list": 0, "download": 0, "upload": 0})

    def test_positive_small_cap_two_uploads_then_cooldown(self):
        files = [drive_file(i) for i in range(5)]
        rc = self._run(files, now=NOW, max_per_cycle=2)
        self.assertEqual(rc, 0)
        st = self._load()
        self.assertEqual(len(st["uploaded"]), 2)
        self.assertEqual(self.api_calls["upload"], 2)
        self.assertEqual(st["cooldown_until"], NOW + DAY)
        self.assertEqual(st["batch_count"], 0)
        self.assertIn("[이번 배치 2/2]", self.last_out)
        self.assertIn("[쿨다운] 2개 업로드 완료", self.last_out)

    def test_env_var_max_per_cycle_positive_enables_cap(self):
        # 환경변수 MAX_PER_CYCLE=3 이면 기본 동작이 다시 3개 상한이 된다.
        os.environ["MAX_PER_CYCLE"] = "3"
        files = [drive_file(i) for i in range(6)]
        rc = self._run(files, now=NOW)  # max_per_cycle 미지정 → 환경변수 사용
        self.assertEqual(rc, 0)
        st = self._load()
        self.assertEqual(len(st["uploaded"]), 3)
        self.assertEqual(self.api_calls["upload"], 3)
        self.assertEqual(st["cooldown_until"], NOW + DAY)
        self.assertEqual(st["batch_count"], 0)
        self.assertIn("[이번 배치 3/3]", self.last_out)
        self.assertIn("[쿨다운] 3개 업로드 완료", self.last_out)

    def test_env_var_max_per_cycle_zero_or_negative_is_unlimited(self):
        for raw in ("0", "-1", "-5"):
            os.environ["MAX_PER_CYCLE"] = raw
            self.assertEqual(uploader.resolve_max_per_cycle(), int(raw))
            self.assertLessEqual(uploader.resolve_max_per_cycle(), 0)

    def test_resolve_max_per_cycle_defaults_and_bad_env(self):
        self.assertEqual(uploader.MAX_PER_CYCLE, 0)
        self.assertEqual(uploader.resolve_max_per_cycle(), 0)
        self.assertEqual(uploader.resolve_max_per_cycle(4), 4)
        os.environ["MAX_PER_CYCLE"] = "abc"
        with mock.patch("sys.stderr", new=io.StringIO()):
            self.assertEqual(uploader.resolve_max_per_cycle(), 0)  # 해석 불가 → 기본값
        os.environ["MAX_PER_CYCLE"] = "  "
        self.assertEqual(uploader.resolve_max_per_cycle(), 0)

    def test_batch_progress_label(self):
        self.assertEqual(uploader.batch_progress_label(5, 0), "이번 배치 5개 (한도까지)")
        self.assertEqual(uploader.batch_progress_label(5, -1), "이번 배치 5개 (한도까지)")
        self.assertEqual(uploader.batch_progress_label(5, 6), "이번 배치 5/6")

    def test_unlimited_stops_on_seventh_file_upload_limit_and_sets_24h_cooldown(self):
        # 1~6번째는 성공, 7번째에서 YouTube uploadLimitExceeded → 즉시 24시간 쿨다운, 8번째는 시도 안 함.
        calls = {"n": 0}

        def upload_fn(*_a):
            calls["n"] += 1
            if calls["n"] == 7:
                raise FakeApiError(
                    "HttpError 400",
                    content=json.dumps({"error": {"errors": [{"reason": "uploadLimitExceeded"}]}}),
                    status=400,
                )
            return f"yt-{calls['n']}"

        files = [drive_file(i) for i in range(10)]
        rc = self._run(files, upload_fn=upload_fn, now=NOW)
        self.assertEqual(rc, 0)
        st = self._load()
        self.assertEqual(len(st["uploaded"]), 6)
        self.assertEqual([u["id"] for u in st["uploaded"]], [f"id{i:02d}" for i in range(6)])
        self.assertEqual(self.api_calls["upload"], 7)  # 7번째 시도에서 멈춤, 8~10번째 미시도
        self.assertEqual(self.api_calls["download"], 7)
        self.assertEqual(st["cooldown_until"], NOW + DAY)
        self.assertEqual(st["batch_count"], 0)
        self.assertIn("uploadLimitExceeded", st["last_error"])
        self.assertFalse(st["auth_required"])
        self.assertIn("[이번 배치 6개 (한도까지)]", self.last_out)
        self.assertIn("[쿨다운]", self.last_out)
        self.assertEqual(list(self.tmp_dir.glob("*")), [])

        # 쿨다운 중 다시 실행 → API 0회
        rc2 = self._run(files, upload_fn=upload_fn, now=NOW + 3599)
        self.assertEqual(rc2, 0)
        self.assertEqual(self.api_calls, {"build": 0, "list": 0, "download": 0, "upload": 0})
        self.assertIn("남은 시간", self.last_out)

    def test_unlimited_quota_exceeded_on_third_file_daily_limit_variant(self):
        calls = {"n": 0}

        def upload_fn(*_a):
            calls["n"] += 1
            if calls["n"] == 3:
                raise FakeApiError(
                    "HttpError 403",
                    content=json.dumps({"error": {"errors": [{"reason": "dailyLimitExceeded"}]}}),
                    status=403,
                )
            return f"yt-{calls['n']}"

        rc = self._run([drive_file(i) for i in range(6)], upload_fn=upload_fn, now=NOW, max_per_cycle=0)
        self.assertEqual(rc, 0)
        st = self._load()
        self.assertEqual(len(st["uploaded"]), 2)
        self.assertEqual(self.api_calls["upload"], 3)
        self.assertEqual(st["cooldown_until"], NOW + DAY)
        self.assertEqual(st["batch_count"], 0)
        self.assertIn("dailyLimitExceeded", st["last_error"])
        self.assertEqual(list(self.tmp_dir.glob("*")), [])

    def test_upload_limit_on_first_file_of_unlimited_cycle_sets_cooldown(self):
        def upload_fn(*_a):
            raise FakeApiError(
                "HttpError 400",
                content=json.dumps({"error": {"errors": [{"reason": "uploadLimitExceeded"}]}}),
                status=400,
            )

        rc = self._run([drive_file(i) for i in range(4)], upload_fn=upload_fn, now=NOW)
        self.assertEqual(rc, 0)
        st = self._load()
        self.assertEqual(st["uploaded"], [])
        self.assertEqual(self.api_calls["upload"], 1)
        self.assertEqual(st["cooldown_until"], NOW + DAY)
        self.assertEqual(st["batch_count"], 0)
        self.assertEqual(list(self.tmp_dir.glob("*")), [])

    def test_quota_error_during_drive_list_sets_24h_cooldown(self):
        exc = FakeApiError(
            "HttpError 403",
            content=json.dumps({"error": {"errors": [{"reason": "quotaExceeded"}]}}),
            status=403,
        )
        rc = self._run([drive_file(0)], list_exc=exc, now=NOW)
        self.assertEqual(rc, 0)
        st = self._load()
        self.assertEqual(st["cooldown_until"], NOW + DAY)
        self.assertEqual(st["batch_count"], 0)
        self.assertIn("quotaExceeded", st["last_error"])
        self.assertEqual(self.api_calls["upload"], 0)
        self.assertEqual(self.api_calls["download"], 0)

    def test_quota_error_during_download_sets_24h_cooldown(self):
        def download_fn(drive, fid, dest):
            Path(dest).write_bytes(b"partial")
            raise FakeApiError(
                "HttpError 403",
                content=json.dumps({"error": {"errors": [{"reason": "quotaExceeded"}]}}),
                status=403,
            )

        rc = self._run([drive_file(0), drive_file(1)], download_fn=download_fn, now=NOW)
        self.assertEqual(rc, 0)
        st = self._load()
        self.assertEqual(st["cooldown_until"], NOW + DAY)
        self.assertEqual(st["batch_count"], 0)
        self.assertIn("quotaExceeded", st["last_error"])
        self.assertEqual(self.api_calls["upload"], 0)
        self.assertEqual(list(self.tmp_dir.glob("*")), [])

    def test_batch_count_persists_across_runs_until_cap_with_explicit_max(self):
        # 상한 6을 명시했을 때: 1회차 4개 → batch_count 4, 2회차 2개 추가 → 6개에서 쿨다운.
        rc1 = self._run([drive_file(i) for i in range(4)], now=NOW, max_per_cycle=6)
        self.assertEqual(rc1, 0)
        st = self._load()
        self.assertEqual(st["batch_count"], 4)
        self.assertEqual(st["cooldown_until"], 0.0)
        self.assertEqual(len(st["uploaded"]), 4)

        rc2 = self._run([drive_file(i) for i in range(6)], now=NOW + 3600, max_per_cycle=6)
        self.assertEqual(rc2, 0)
        self.assertEqual(self.api_calls["upload"], 2)  # 이미 올린 4개는 건너뜀
        st = self._load()
        self.assertEqual(len(st["uploaded"]), 6)
        self.assertEqual(st["batch_count"], 0)
        self.assertEqual(st["cooldown_until"], NOW + 3600 + DAY)

    def test_batch_count_persists_in_unlimited_mode_without_cooldown(self):
        # 제한 없음에서는 batch_count 가 6을 넘어도 쿨다운을 걸지 않는다.
        self._save({
            "uploaded": [],
            "cooldown_until": 0.0,
            "batch_count": 6,
            "auth_required": False,
            "last_error": "",
        })
        rc = self._run([drive_file(i) for i in range(9)], now=NOW)
        self.assertEqual(rc, 0)
        st = self._load()
        self.assertEqual(len(st["uploaded"]), 9)
        self.assertEqual(self.api_calls["upload"], 9)
        self.assertEqual(st["batch_count"], 15)
        self.assertEqual(st["cooldown_until"], 0.0)
        self.assertIn("[이번 배치 7개 (한도까지)]", self.last_out)
        self.assertIn("[이번 배치 15개 (한도까지)]", self.last_out)
        self.assertNotIn("[쿨다운]", self.last_out)

    def test_skips_already_uploaded_files(self):
        self._save({
            "uploaded": [{"id": "id00", "name": "video00.mkv", "youtube_id": "yt-0"}],
            "cooldown_until": 0.0,
            "batch_count": 0,
            "auth_required": False,
            "last_error": "",
        })
        rc = self._run([drive_file(0), drive_file(1), drive_file(2)], now=NOW)
        self.assertEqual(rc, 0)
        st = self._load()
        self.assertEqual([u["id"] for u in st["uploaded"]], ["id00", "id01", "id02"])
        self.assertEqual(self.api_calls["upload"], 2)

    def test_new_id_same_name_and_size_is_skipped(self):
        # 다른 파일 ID지만 이미 업로드한 기록과 이름·크기가 같으면 다운로드도 업로드도 하지 않는다.
        self._save({
            "uploaded": [{
                "id": "old-id",
                "name": "video01.mkv",
                "size": 123456,
                "youtube_id": "yt-old",
                "uploaded_at": "2026-12-29T18:00:00+09:00",
            }],
            "cooldown_until": 0.0,
            "batch_count": 2,
            "auth_required": False,
            "last_error": "",
        })
        rc = self._run([drive_file(1, name="video01.mkv", size="123456")], now=NOW)
        self.assertEqual(rc, 0)
        self.assertEqual(self.api_calls["download"], 0)
        self.assertEqual(self.api_calls["upload"], 0)
        st = self._load()
        self.assertEqual(len(st["uploaded"]), 1)
        self.assertEqual(st["batch_count"], 2)
        self.assertEqual(st["cooldown_until"], 0.0)
        self.assertIn("[건너뜀] video01.mkv (123456B) — 이미 업로드된 동일 이름·크기 파일", self.last_out)

    def test_two_duplicates_in_same_cycle_only_first_uploads(self):
        files = [
            drive_file(1, name="same.mkv", size="999"),
            drive_file(2, name="same.mkv", size="999"),
        ]
        rc = self._run(files, now=NOW)
        self.assertEqual(rc, 0)
        self.assertEqual(self.api_calls["download"], 1)
        self.assertEqual(self.api_calls["upload"], 1)
        st = self._load()
        self.assertEqual([u["id"] for u in st["uploaded"]], ["id01"])
        self.assertEqual(st["uploaded"][0]["name"], "same.mkv")
        self.assertEqual(st["uploaded"][0]["size"], 999)
        self.assertEqual(st["batch_count"], 1)
        self.assertIn("[건너뜀] same.mkv (999B)", self.last_out)

    def test_same_name_different_size_is_uploaded(self):
        self._save({
            "uploaded": [{
                "id": "old-id",
                "name": "video01.mkv",
                "size": 111,
                "youtube_id": "yt-old",
            }],
            "cooldown_until": 0.0,
            "batch_count": 0,
            "auth_required": False,
            "last_error": "",
        })
        rc = self._run([drive_file(1, name="video01.mkv", size="222")], now=NOW)
        self.assertEqual(rc, 0)
        self.assertEqual(self.api_calls["download"], 1)
        self.assertEqual(self.api_calls["upload"], 1)
        st = self._load()
        self.assertEqual([u["id"] for u in st["uploaded"]], ["old-id", "id01"])
        self.assertNotIn("[건너뜀]", self.last_out)

    def test_legacy_uploaded_record_without_size_does_not_crash(self):
        self._save({
            "uploaded": [
                {"id": "id00", "name": "video00.mkv", "youtube_id": "yt-0"},
                {"id": "legacy", "name": "video01.mkv"},
                {"id": "noname", "size": 123456},
                {"id": "badsize", "name": "video02.mkv", "size": "abc"},
            ],
            "cooldown_until": 0.0,
            "batch_count": 0,
            "auth_required": False,
            "last_error": "",
        })
        pairs = uploader.uploaded_name_sizes(self._load())
        self.assertEqual(pairs, set())
        rc = self._run([drive_file(0), drive_file(1)], now=NOW)
        self.assertEqual(rc, 0)
        # id00 은 ID 로 건너뛰고, id01 은 예전 기록에 size 가 없으니 정상 업로드된다.
        self.assertEqual(self.api_calls["upload"], 1)
        st = self._load()
        self.assertEqual(st["uploaded"][-1]["id"], "id01")
        self.assertEqual(st["uploaded"][-1]["size"], 123456)
        self.assertEqual(st["batch_count"], 1)

    def test_uploaded_name_sizes_parses_valid_records_only(self):
        state = {
            "uploaded": [
                "string-entry",
                {"id": "a", "name": "a.mkv", "size": "100"},
                {"id": "b", "name": "b.mkv", "size": 200},
                {"id": "c", "name": "", "size": 300},
                {"id": "d", "name": "d.mkv", "size": -1},
                {"id": "e", "name": "e.mkv", "size": None},
                {"id": "f", "name": "f.mkv", "size": True},
                None,
            ]
        }
        self.assertEqual(uploader.uploaded_name_sizes(state), {("a.mkv", 100), ("b.mkv", 200)})

    def test_expired_cooldown_allows_run_and_clears_it(self):
        self._save({
            "uploaded": [],
            "cooldown_until": NOW - 1,
            "batch_count": 0,
            "auth_required": False,
            "last_error": "",
        })
        rc = self._run([drive_file(0)], now=NOW)
        self.assertEqual(rc, 0)
        self.assertEqual(self.api_calls["upload"], 1)
        st = self._load()
        self.assertEqual(st["cooldown_until"], 0.0)
        self.assertEqual(st["batch_count"], 1)

    def test_no_new_files_does_nothing(self):
        rc = self._run([], now=NOW)
        self.assertEqual(rc, 0)
        self.assertEqual(self.api_calls["upload"], 0)
        self.assertIn("새로 업로드할 영상이 없습니다", self.last_out)
        st = self._load()
        self.assertEqual(st["uploaded"], [])

    def test_list_error_sets_last_error_exit_1(self):
        rc = self._run([], list_exc=FakeApiError("network unreachable", status=500), now=NOW)
        self.assertEqual(rc, 1)
        st = self._load()
        self.assertIn("network unreachable", st["last_error"])
        self.assertEqual(st["cooldown_until"], 0.0)
        self.assertFalse(st["auth_required"])
        self.assertEqual(self.api_calls["upload"], 0)

    def test_download_error_cleans_temp_and_stops(self):
        def download_fn(drive, fid, dest):
            Path(dest).write_bytes(b"partial")
            raise RuntimeError("drive download failed")

        rc = self._run([drive_file(0), drive_file(1)], download_fn=download_fn, now=NOW)
        self.assertEqual(rc, 1)
        self.assertEqual(self.api_calls["upload"], 0)
        self.assertEqual(list(self.tmp_dir.glob("*")), [])
        st = self._load()
        self.assertIn("drive download failed", st["last_error"])

    def test_atomic_save_state_leaves_no_tmp_and_preserves_old_on_failure(self):
        uploader.save_state(self.state_path, {
            "uploaded": ["keep-me"],
            "cooldown_until": 0.0,
            "batch_count": 1,
            "auth_required": False,
            "last_error": "",
        })
        self.assertEqual(sorted(p.name for p in self.tmp.iterdir()), ["state.json"])
        with mock.patch.object(uploader.os, "replace", side_effect=OSError("disk full")):
            with self.assertRaises(OSError):
                uploader.save_state(self.state_path, {
                    "uploaded": ["new"],
                    "cooldown_until": 0.0,
                    "batch_count": 0,
                    "auth_required": False,
                    "last_error": "",
                })
        # 실패 시 기존 state.json 유지, 임시파일 잔여물 없음
        self.assertEqual(self._load()["uploaded"], ["keep-me"])
        self.assertEqual(sorted(p.name for p in self.tmp.iterdir()), ["state.json"])

    def test_list_drive_videos_filters_extensions_and_paginates(self):
        pages = [
            {
                "nextPageToken": "p2",
                "files": [
                    {"id": "a", "name": "clip1.mkv", "modifiedTime": "2026-12-03T00:00:00Z"},
                    {"id": "b", "name": "notes.txt"},
                    {"id": "c", "name": "clip2.MP4", "modifiedTime": "2026-12-02T00:00:00Z"},
                ],
            },
            {
                "files": [
                    {"id": "d", "name": "other.avi"},
                    {"id": "e", "name": "clip3.mp4", "modifiedTime": "2026-12-01T00:00:00Z"},
                ],
            },
        ]
        queries = []

        class FakeRequest:
            def __init__(self, page):
                self.page = page

            def execute(self):
                return self.page

        class FakeFiles:
            def list(self, **kwargs):
                queries.append(kwargs)
                return FakeRequest(pages[len(queries) - 1])

        drive = types.SimpleNamespace(files=lambda: FakeFiles())
        got = uploader.list_drive_videos(drive, None)
        self.assertEqual([f["id"] for f in got], ["e", "c", "a"])  # modifiedTime 오래된 순
        self.assertIn("'root' in parents", queries[0]["q"])
        self.assertEqual(queries[0]["pageToken"], None)
        self.assertEqual(queries[1]["pageToken"], "p2")

        queries.clear()
        uploader.list_drive_videos(drive, "FOLDER_123")
        self.assertIn("'FOLDER_123' in parents", queries[0]["q"])

    def test_upload_to_youtube_private_and_8mb_resumable(self):
        captured = {}

        class FakeMediaFileUpload:
            def __init__(self, filename, chunksize=None, resumable=False):
                captured["filename"] = filename
                captured["chunksize"] = chunksize
                captured["resumable"] = resumable

        fake_http = types.ModuleType("googleapiclient.http")
        fake_http.MediaFileUpload = FakeMediaFileUpload
        fake_pkg = types.ModuleType("googleapiclient")
        fake_pkg.http = fake_http

        class FakeRequest:
            def __init__(self):
                self.n = 0

            def next_chunk(self):
                self.n += 1
                if self.n == 1:
                    return (types.SimpleNamespace(progress=lambda: 0.5), None)
                return (None, {"id": "VID123"})

        class FakeVideos:
            def insert(self, **kwargs):
                captured.update(kwargs)
                return FakeRequest()

        youtube = types.SimpleNamespace(videos=lambda: FakeVideos())
        f = self.tmp / "sample.mkv"
        f.write_bytes(b"x" * 16)
        with mock.patch.dict(sys.modules, {"googleapiclient": fake_pkg, "googleapiclient.http": fake_http}):
            with redirect_stdout(io.StringIO()):
                vid = uploader.upload_to_youtube(youtube, f, title="Sample title")
        self.assertEqual(vid, "VID123")
        self.assertEqual(captured["part"], "snippet,status")
        self.assertEqual(captured["body"]["status"]["privacyStatus"], "private")
        self.assertIs(captured["body"]["status"]["selfDeclaredMadeForKids"], False)
        self.assertEqual(captured["body"]["snippet"]["title"], "Sample title")
        self.assertEqual(captured["chunksize"], 8 * 1024 * 1024)
        self.assertTrue(captured["resumable"])

    def test_cmd_status_outputs_fields_without_api(self):
        self._save({
            "uploaded": [{"id": "a"}, {"id": "b"}],
            "cooldown_until": NOW + 3661,
            "batch_count": 3,
            "auth_required": False,
            "last_error": "",
        })
        out = io.StringIO()
        with mock.patch.object(uploader, "build_services", side_effect=AssertionError("API called!")), \
                redirect_stdout(out):
            rc = uploader.cmd_status(self.state_path, now_fn=lambda: NOW)
        text = out.getvalue()
        self.assertEqual(rc, 0)
        self.assertIn("cooldown_until", text)
        self.assertIn("남은 시간 1시간 1분 1초", text)
        self.assertIn("batch_count     : 3 (제한 없음)", text)
        self.assertIn("max_per_cycle   : 제한 없음 (한도까지 시도)", text)
        self.assertNotIn("3 / 0", text)
        self.assertIn("2건", text)
        self.assertIn("auth_required", text)
        self.assertIn("False", text)

    def test_cmd_status_capped_when_env_or_argument_sets_positive_cap(self):
        self._save({
            "uploaded": [],
            "cooldown_until": 0.0,
            "batch_count": 2,
            "auth_required": False,
            "last_error": "",
        })
        # 환경변수 MAX_PER_CYCLE=6 → 상한 표시
        out = io.StringIO()
        with mock.patch.dict(os.environ, {"MAX_PER_CYCLE": "6"}), redirect_stdout(out):
            rc = uploader.cmd_status(self.state_path, now_fn=lambda: NOW)
        text = out.getvalue()
        self.assertEqual(rc, 0)
        self.assertIn("batch_count     : 2 / 6", text)
        self.assertIn("max_per_cycle   : 6개", text)
        self.assertNotIn("제한 없음", text)

        # 인자로 직접 양수 상한을 주는 경우
        os.environ.pop("MAX_PER_CYCLE", None)
        out = io.StringIO()
        with redirect_stdout(out):
            rc = uploader.cmd_status(self.state_path, now_fn=lambda: NOW, max_per_cycle=6)
        text = out.getvalue()
        self.assertEqual(rc, 0)
        self.assertIn("batch_count     : 2 / 6", text)

        # 0 이하 → 제한 없음
        out = io.StringIO()
        with redirect_stdout(out):
            rc = uploader.cmd_status(self.state_path, now_fn=lambda: NOW, max_per_cycle=0)
        text = out.getvalue()
        self.assertEqual(rc, 0)
        self.assertIn("batch_count     : 2 (제한 없음)", text)

    def test_cmd_auth_relaxes_oauthlib_scope_check(self):
        # include_granted_scopes 로 기존 스코프가 함께 돌아와도 토큰 교환이 실패하지 않도록
        # InstalledAppFlow 호출 전에 OAUTHLIB_RELAX_TOKEN_SCOPE=1 이 설정되어야 한다.
        with mock.patch.dict(os.environ, {}, clear=False):
            os.environ.pop("OAUTHLIB_RELAX_TOKEN_SCOPE", None)
            code = uploader.cmd_auth(
                client_secret_path=self.tmp / "missing_client_secret.json",
                token_path=self.token_path,
                state_path=self.state_path,
            )
            self.assertEqual(code, 2)
            self.assertEqual(os.environ.get("OAUTHLIB_RELAX_TOKEN_SCOPE"), "1")

    def test_extract_code(self):
        code, err = uploader.extract_code("http://localhost/?code=4/0AbC-xyz&scope=https://x")
        self.assertEqual(code, "4/0AbC-xyz")
        self.assertIsNone(err)
        code, err = uploader.extract_code("http://localhost/?error=access_denied")
        self.assertIsNone(code)
        self.assertEqual(err, "access_denied")
        code, err = uploader.extract_code("raw-code-123")
        self.assertEqual(code, "raw-code-123")
        code, err = uploader.extract_code("   ")
        self.assertIsNone(code)
        self.assertEqual(err, "empty")

    def test_parse_args_modes(self):
        self.assertTrue(uploader.parse_args(["--auth"]).auth)
        self.assertTrue(uploader.parse_args(["--status"]).status)
        args = uploader.parse_args(["--run", "--folder", "F123"])
        self.assertTrue(args.run)
        self.assertEqual(args.folder, "F123")
        with redirect_stdout(io.StringIO()), mock.patch("sys.stderr", new=io.StringIO()):
            with self.assertRaises(SystemExit):
                uploader.parse_args([])


if __name__ == "__main__":
    unittest.main(verbosity=2)
