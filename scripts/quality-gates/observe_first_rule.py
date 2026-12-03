"""离线记录一次首条规则任务；每次运行生成一行匿名 CSV。"""
import argparse
import csv
import time
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("file", type=Path, help="本轮观察 CSV")
    parser.add_argument("participant", choices=[f"P{i}" for i in range(1, 6)])
    parser.add_argument("--round", choices=["基线", "复测"], required=True)
    args = parser.parse_args()
    with args.file.open("a+", newline="", encoding="utf-8-sig") as output:
        output.seek(0)
        if any(row["参与者"] == args.participant and row["轮次"] == args.round for row in csv.DictReader(output)):
            parser.error("此轮次已经记录该参与者")
        input("任务说明交给参与者后按回车开始：")
        start = time.monotonic()
        counts = {"回退": 0, "错误绑定": 0, "求助": 0}
        while True:
            action = input("记录 回退 / 错误绑定 / 求助 / 完成 / 中止：").strip()
            if action in counts:
                counts[action] += 1
            if action in {"完成", "中止"}:
                break
        elapsed = round(time.monotonic() - start, 1)
        page = input("首次卡住的页面（没有则留空）：").strip()
        note = input("可观察到的行为（请勿填写姓名、凭据或客户数据）：").strip()
        record = {"参与者": args.participant, "轮次": args.round, "结果": action, "用时秒": elapsed,
                  **counts, "首次卡住页面": page, "行为记录": note}
        output.seek(0, 2)
        writer = csv.DictWriter(output, fieldnames=list(record))
        if output.tell() == 0:
            writer.writeheader()
        writer.writerow(record)


if __name__ == "__main__":
    main()
