#!/usr/bin/env python3
"""Check resolved dependency licenses and notices in the final APK/AAB."""

from __future__ import annotations

import re
import sys
import zipfile
from html.parser import HTMLParser
from pathlib import Path


REPORT = Path("app/build/reports/dependency-license/index.html")
APK = Path("app/build/outputs/apk/release/app-release.apk")
AAB = Path("app/build/outputs/bundle/release/app-release.aab")

REQUIRED_LICENSE_ASSETS = (
    "Apache-2.0.txt",
    "MPL-2.0.txt",
    "LLVM-exception.txt",
)


class ParagraphParser(HTMLParser):
    def __init__(self) -> None:
        super().__init__()
        self.paragraphs: list[str] = []
        self._inside = False
        self._parts: list[str] = []

    def handle_starttag(self, tag: str, attrs) -> None:
        if tag == "p":
            self._inside = True
            self._parts = []

    def handle_data(self, data: str) -> None:
        if self._inside:
            self._parts.append(data)

    def handle_endtag(self, tag: str) -> None:
        if tag == "p" and self._inside:
            self.paragraphs.append(" ".join(" ".join(self._parts).split()))
            self._inside = False


def fail(message: str) -> None:
    print(f"::error::{message}")
    raise SystemExit(1)


def check_report() -> None:
    if not REPORT.is_file():
        fail(f"许可证报告不存在：{REPORT}")

    parser = ParagraphParser()
    parser.feed(REPORT.read_text(encoding="utf-8"))

    entries: list[dict[str, str]] = []
    current: dict[str, str] | None = None
    for paragraph in parser.paragraphs:
        match = re.match(
            r"(\d+)\.\s*Group:\s*(\S+)\s*Name:\s*(\S+)\s*Version:\s*(\S+)",
            paragraph,
        )
        if match:
            current = {
                "number": match.group(1),
                "group": match.group(2),
                "name": match.group(3),
                "version": match.group(4),
                "license": "",
            }
            entries.append(current)
        elif paragraph.startswith("POM License:") and current is not None:
            current["license"] = paragraph

    if not entries:
        fail("许可证报告里没有解析到任何依赖。")

    missing = [
        f'{item["group"]}:{item["name"]}:{item["version"]}'
        for item in entries
        if not item["license"]
    ]
    if missing:
        fail("以下依赖没有许可证声明：\n" + "\n".join(missing))

    unknown = []
    for item in entries:
        license_text = item["license"]
        if "Apache" in license_text:
            continue
        if (
            item["group"] == "com.google.oboe"
            and item["name"] == "oboe"
            and "The Oboe License" in license_text
            and "github.com/google/oboe/blob/main/LICENSE" in license_text
        ):
            continue
        unknown.append(
            f'{item["group"]}:{item["name"]}:{item["version"]} -> {license_text}'
        )

    if unknown:
        fail(
            "发现尚未审核的许可证类型，请先核对并补齐声明：\n"
            + "\n".join(unknown)
        )

    print(f"许可证报告检查通过：{len(entries)} 条依赖均有已审核的许可证声明。")


def check_archive(path: Path, is_bundle: bool) -> None:
    if not path.is_file():
        fail(f"发布包不存在：{path}")

    with zipfile.ZipFile(path) as archive:
        names = set(archive.namelist())

    prefix = "base/" if is_bundle else ""
    for license_name in REQUIRED_LICENSE_ASSETS:
        expected = f"{prefix}assets/third_party_licenses/{license_name}"
        if expected not in names:
            fail(f"{path.name} 缺少许可证文本：{expected}")

    notices = (
        f"{prefix}assets/THIRD_PARTY_NOTICES.md",
        (
            f"{prefix}root/okhttp3/internal/publicsuffix/NOTICE"
            if is_bundle
            else "okhttp3/internal/publicsuffix/NOTICE"
        ),
    )
    for expected in notices:
        if expected not in names:
            fail(f"{path.name} 缺少第三方 NOTICE：{expected}")

    public_suffixes = (
        f"{prefix}root/okhttp3/internal/publicsuffix/publicsuffixes.gz"
        if is_bundle
        else "okhttp3/internal/publicsuffix/publicsuffixes.gz"
    )
    if public_suffixes not in names:
        fail(f"{path.name} 缺少 OkHttp Public Suffix List 数据：{public_suffixes}")

    for abi in ("arm64-v8a", "x86_64"):
        for library in (
            "liboboe.so",
            "libandroidx.graphics.path.so",
            "libc++_shared.so",
            "libsonicmix.so",
        ):
            expected = f"{prefix}lib/{abi}/{library}"
            if expected not in names:
                fail(f"{path.name} 缺少已登记的原生库：{expected}")

    print(f"{path.name}：许可证文本、NOTICE 和原生库检查通过。")


def main() -> None:
    check_report()
    check_archive(APK, is_bundle=False)
    check_archive(AAB, is_bundle=True)


if __name__ == "__main__":
    main()
