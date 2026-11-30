"""Verify the synthetic credit-report workflow through real HTTP and SFTP endpoints."""
import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import hashlib
import io
import json
from pathlib import Path
import time
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import Request, urlopen
import uuid

import paramiko


def call(base, path, auth, *, payload=None, query=None, status=200):
    url = base.rstrip("/") + path + ("?" + urlencode(query) if query else "")
    req = Request(url, data=None if payload is None else json.dumps(payload).encode(),
                  headers={"Authorization": auth, "Content-Type": "application/json"})
    try:
        response = urlopen(req, timeout=20)
    except HTTPError as error:
        response = error
    with response:
        value = json.load(response)
        assert response.status == status, (path, response.status, value.get("code"))
        return value


def login(base, cfg):
    credentials = (cfg["pboc_username"] + ":" + cfg["pboc"]).encode()
    data = call(base, "/pboc/auth", "Basic " + base64.b64encode(credentials).decode(), payload={})
    assert data["token_type"] == "Bearer" and data["expires_in"] > 0
    return "Bearer " + data["access_token"]


@contextmanager
def sftp(cfg, host, port, upload):
    with paramiko.Transport((host, port)) as ssh:
        ssh.start_client(timeout=10)
        fingerprint = base64.b64encode(hashlib.sha256(ssh.get_remote_server_key().asbytes()).digest()).decode().rstrip("=")
        assert "SHA256:" + fingerprint == cfg["sftp_host_fingerprint"]
        prefix = "sftp_upload_" if upload else "sftp_"
        ssh.auth_password(cfg[prefix+"username"], cfg[prefix+"password"])
        with paramiko.SFTPClient.from_transport(ssh) as client:
            yield client


def upload_samples(client):
    samples = Path(__file__).resolve().parents[1] / "src/main/resources/fixtures"
    try:
        client.stat("/inbox/samples")
    except FileNotFoundError:
        client.mkdir("/inbox/samples")
    for name in ("authorization.pdf", "guarantee.pdf"):
        data = (samples / name).read_bytes()
        dest = "/inbox/samples/" + name
        try:
            with client.open(dest, "rb") as remote:
                assert remote.read() == data, "sample name already contains different material"
        except FileNotFoundError:
            temp = dest + "." + uuid.uuid4().hex + ".part"
            client.putfo(io.BytesIO(data), temp)
            client.rename(temp, dest)


def poll(base, path, token, serial):
    states = []
    deadline = time.monotonic() + 45
    while time.monotonic() < deadline:
        data = call(base, path, token, query={"serial": serial})
        states.append(data["code"])
        if data["code"] != "PENDING":
            return data, states
        time.sleep(.18)
    raise AssertionError(f"{path}: terminal response timeout")


def application(request_id):
    return {"request_id": request_id, "name": "Synthetic applicant", "idcard_no": "DEMO-DOC-001", "mobile_no": "DEMO-TEL-001",
            "live_photo_url": "http://hengshu-supplier:28084/fixtures/live.jpg", "id_photo_url": "http://hengshu-supplier:28084/fixtures/id.jpg",
            "authorization_path": "samples/authorization.pdf", "guarantee_path": "samples/guarantee.pdf"}


def verify(args):
    cfg = json.loads(args.bindings.read_text("utf-8-sig"))
    base = args.url
    token = login(base, cfg)
    with sftp(cfg, args.sftp_host, args.sftp_port, True) as client:
        upload_samples(client)
    call(base, "/pboc/status", "Bearer invalid", query={"serial": "bad"}, status=401)
    call(base, "/pboc/apply", token, payload=dict(application(args.run_id), live_photo_url="https://unapproved.invalid/image"), status=400)
    cases = [("PASS", True, True, 700), ("LATE", True, True, 665), ("REJECT", True, True, 460),
             ("EDGE", True, True, 460), ("FREE", True, False, 700), ("NULL", True, True, None),
             ("NO-HIT", False, True, None), ("NO-HIT-FREE", False, False, None)]
    fresh = True
    for case, found, billed, score in cases:
        app = application("DEMO-PBOC-" + case + "-" + args.run_id)
        if case == "PASS":
            try:
                call(base, "/pboc/status", token, query={"request_id": app["request_id"]})
                fresh = False
            except AssertionError as exc:
                if not exc.args or exc.args[0][1] != 404:
                    raise
            with ThreadPoolExecutor(max_workers=12) as pool:
                replies = list(pool.map(lambda _:call(base, "/pboc/apply", token, payload=app), range(24)))
            serials = {r["serial"] for r in replies}
            assert len(serials) == 1
            serial = serials.pop()
            call(base, "/pboc/apply", token, payload=dict(app, name="different input"), status=409)
            if args.other_bindings:
                other_token = login(base, json.loads(args.other_bindings.read_text("utf-8-sig")))
                call(base, "/pboc/status", other_token, query={"serial": serial}, status=404)
        else:
            serial = call(base, "/pboc/apply", token, payload=app)["serial"]
        if case == "PASS" and args.stop_after == "apply":
            print("ACCEPTED", serial); return
        status, seen = poll(base, "/pboc/status", token, serial)
        assert status["code"] == "READY" and status["reportFound"] is found and status["billable"] is billed
        receipt = call(base, "/pboc/status", token, query={"request_id": app["request_id"]})
        assert receipt == status
        if case == "PASS" and args.stop_after == "receipt":
            print("RECEIPT", status["receiptId"]); return
        if found:
            report, delivery = poll(base, "/pboc/report", token, serial)
            if fresh:
                assert "PENDING" in delivery
            assert report["code"] == "READY"
            score_input = {k:report[k] for k in ["serial","reportId","reportVersion","report"]}
            score_input["modelVersion"] = "PBOC_DEMO_V1"
            call(base, "/model/score", token, payload=dict(score_input, report={"badDebt":0}), status=422)
            final = call(base, "/model/score", token, payload=score_input)
            assert final["score"] == score and final["modelVersion"] == "PBOC_DEMO_V1"
            assert final["missingFields"] == (["badDebt"] if case == "NULL" else [])
            assert call(base, "/model/score", token, payload=score_input) == final
        else:
            final = status
        with sftp(cfg, args.sftp_host, args.sftp_port, False) as client:
            with client.open(final["report_path"], "rb") as f:
                saved = json.load(f)
            assert saved["score"] == score and saved["serial"] == serial and saved["reportFound"] is found
            if found: assert saved["report"] == {"badDebt":final["report"]["badDebt"]}
            else: assert saved["report"] is None
        print(case, serial, status["receiptId"], "billable", billed, "score", score)
    # Distinguish technical failures from completed no-report outcomes.
    for case, change in [("MISSING-MATERIAL", {"authorization_path":"samples/missing.pdf"}),
                         ("BAD-DIGEST", {"live_photo_sha256":"0"*64})]:
        app = dict(application(case + "-" + args.run_id), **change)
        serial = call(base, "/pboc/apply", token, payload=app)["serial"]
        status, _ = poll(base, "/pboc/status", token, serial)
        assert status["code"] == "ERROR" and status["billable"] is False and "receiptId" not in status
    fixture = Path(__file__).resolve().parents[1] / "src/main/resources/fixtures/live.jpg"
    digest = hashlib.sha256(fixture.read_bytes()).hexdigest()
    versioned = application("PHOTO-VERSION-" + args.run_id)
    versioned["live_photo_url"] += "#sha256=" + digest
    accepted = call(base, "/pboc/apply", token, payload=versioned)
    result, _ = poll(base, "/pboc/status", token, accepted["serial"])
    assert result["code"] == "READY" and result["reportFound"] is True
    different = dict(versioned, live_photo_url=versioned["live_photo_url"].replace(digest, "0" * 64))
    call(base, "/pboc/apply", token, payload=different, status=409)
    different["request_id"] += "-WRONG"
    failed = call(base, "/pboc/apply", token, payload=different)
    result, _ = poll(base, "/pboc/status", token, failed["serial"])
    assert result["reason"] == "LIVE_PHOTO_DIGEST_MISMATCH" and result["billable"] is False
    for case in ["BILLED-FAIL","SCORE-FAIL"]:
        app = application("DEMO-PBOC-" + case + "-" + args.run_id)
        serial = call(base, "/pboc/apply", token, payload=app)["serial"]
        status, _ = poll(base, "/pboc/status", token, serial)
        assert status["billable"] is True
        report, _ = poll(base, "/pboc/report", token, serial)
        if case == "BILLED-FAIL":
            assert report["code"] == "REPORT_FAILED"
        else:
            payload = {k:report[k] for k in ["serial","reportId","reportVersion","report"]}
            call(base,"/model/score",token,payload=dict(payload,modelVersion="PBOC_DEMO_V1"),status=503)
        assert call(base,"/pboc/status",token,query={"serial":serial}) == status
    print("PASS: two SFTP inputs, real photo downloads, duplicate applications, terminal receipts, report polling and golden scores")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bindings", type=Path, required=True)
    parser.add_argument("--other-bindings", type=Path)
    parser.add_argument("--url", default="http://127.0.0.1:28084")
    parser.add_argument("--sftp-host", default="127.0.0.1")
    parser.add_argument("--sftp-port", type=int, default=22084)
    parser.add_argument("--run-id", default=uuid.uuid4().hex)
    parser.add_argument("--stop-after", choices=["apply","receipt","complete"], default="complete")
    verify(parser.parse_args())
