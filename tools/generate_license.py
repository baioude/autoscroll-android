#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""离线授权码生成工具。

用法：
    python generate_license.py W
    python generate_license.py M
    python generate_license.py Y
    python generate_license.py M --date 20260101

签名算法必须与 Android 端 LicenseManager.kt 完全一致：
    message = "autoscroll-v1|<类型>|<到期日 yyyyMMdd>"
    signature = HMAC-SHA256(key=SALT, message).hexdigest()[:6].upper()

本工具只依赖 Python 标准库，Python 3.6 及以上均可运行。
"""

import argparse
import datetime
import hashlib
import hmac

MAGIC = "autoscroll-v1"
SALT = "autoscroll-offline-v1-9f3c2a7b"

# 类型 -> 有效天数，与授权价格档位对应
PLANS = {
    "W": 7,     # 周卡，0.5 元
    "M": 30,    # 月卡，1.5 元
    "Y": 365,   # 年卡，10 元
}

PLAN_NAMES = {
    "W": "周卡（7 天，0.5 元）",
    "M": "月卡（30 天，1.5 元）",
    "Y": "年卡（365 天，10 元）",
}


def sign(kind: str, expire_date: str) -> str:
    """计算 6 位大写十六进制签名。"""
    message = "{}|{}|{}".format(MAGIC, kind, expire_date)
    digest = hmac.new(
        SALT.encode("utf-8"),
        message.encode("utf-8"),
        hashlib.sha256,
    ).hexdigest()
    return digest[:6].upper()


def generate(kind: str, start_date: datetime.date = None):
    """生成授权码与到期日。start_date 为空时使用今天。"""
    days = PLANS[kind]
    base = start_date or datetime.date.today()
    expire = base + datetime.timedelta(days=days)
    expire_text = expire.strftime("%Y%m%d")
    code = "AS-{}-{}-{}".format(kind, expire_text, sign(kind, expire_text))
    return code, expire


def main() -> None:
    parser = argparse.ArgumentParser(description="自动滑动助手离线授权码生成工具")
    parser.add_argument("kind", choices=sorted(PLANS.keys()), help="授权类型：W 周卡 / M 月卡 / Y 年卡")
    parser.add_argument(
        "--date",
        dest="date_text",
        default=None,
        help="起始日期，格式 yyyyMMdd，默认为今天",
    )
    args = parser.parse_args()

    start_date = None
    if args.date_text:
        try:
            start_date = datetime.datetime.strptime(args.date_text, "%Y%m%d").date()
        except ValueError:
            parser.error("起始日期格式不正确，应为 yyyyMMdd，例如 20260101")

    code, expire = generate(args.kind, start_date)
    print("档位：{}".format(PLAN_NAMES[args.kind]))
    print("授权码：{}".format(code))
    print("到期日：{}".format(expire.strftime("%Y-%m-%d")))


if __name__ == "__main__":
    main()
