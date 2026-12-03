"""Measure an isolated workbench server (Python 3, requests, PyMySQL).

Provide a local server URL, project IDs, and one or more console usernames.
BENCH_PASSWORD_<index> supplies each password (index starts at 1).
BENCH_MYSQL_PORT, BENCH_MYSQL_USER, BENCH_MYSQL_PASSWORD configure a separate
observer; BENCH_DB_APP_USER names the service account whose traffic is measured.
Use a dedicated database instance without concurrent business traffic.
"""
import argparse
import json
import math
import os
import statistics
import time
from urllib.parse import urlsplit

import pymysql
import requests


def counters(cursor, app_user):
    cursor.execute("SELECT VARIABLE_VALUE FROM performance_schema.status_by_user "
                   "WHERE USER=%s AND VARIABLE_NAME='Bytes_sent'", (app_user,))
    received = int(cursor.fetchone()[0])
    cursor.execute("SELECT COUNT_STAR FROM performance_schema.events_statements_summary_by_user_by_event_name "
                   "WHERE USER=%s AND EVENT_NAME='statement/sql/select'", (app_user,))
    return received, int(cursor.fetchone()[0])


def check(response):
    response.raise_for_status()
    body = response.json()
    if body["code"] != "000000":
        raise ValueError(f"request failed with platform code {body['code']}")
    return body["data"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", required=True)
    parser.add_argument("--projects", required=True, nargs="+", type=int)
    parser.add_argument("--users", required=True, nargs="+")
    parser.add_argument("--samples", default=20, type=int)
    args = parser.parse_args()
    if urlsplit(args.url).hostname not in {"localhost", "127.0.0.1", "::1"} or args.samples < 1:
        parser.error("use a local isolated server and at least one sample")
    app_user = os.environ["BENCH_DB_APP_USER"]
    with pymysql.connect(host="127.0.0.1", port=int(os.environ["BENCH_MYSQL_PORT"]),
                         user=os.environ["BENCH_MYSQL_USER"], password=os.environ["BENCH_MYSQL_PASSWORD"],
                         autocommit=True) as observer, observer.cursor() as cursor:
        for index, user in enumerate(args.users, 1):
            with requests.Session() as http:
                http.trust_env = False
                check(http.post(f"{args.url}/api/auth/console/login", timeout=15, json={
                    "username": user, "password": os.environ[f"BENCH_PASSWORD_{index}"]}))
                for project in args.projects:
                    url = f"{args.url}/api/rule/project/{project}/workbench"
                    for _ in range(3):
                        check(http.get(url, timeout=60))
                    times, reads, sizes = [], [], []
                    for _ in range(args.samples):
                        bytes_before, queries_before = counters(cursor, app_user)
                        start = time.perf_counter()
                        result = check(http.get(url, timeout=60))
                        times.append((time.perf_counter() - start) * 1000)
                        bytes_after, queries_after = counters(cursor, app_user)
                        if result.get("warnings"):
                            raise RuntimeError(f"incomplete workbench for project {project}")
                        reads.append(queries_after - queries_before)
                        sizes.append(bytes_after - bytes_before)
                    print(json.dumps(dict(user=user, project=project, samples=args.samples,
                                          median_selects=statistics.median(reads),
                                          median_mysql_bytes=statistics.median(sizes),
                                          p95_ms=round(sorted(times)[math.ceil(.95 * len(times)) - 1], 2))),
                          flush=True)


if __name__ == "__main__":
    main()
