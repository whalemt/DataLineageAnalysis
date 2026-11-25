"""Capture the DB2LOOK lineage UI screenshots used by README.

Run from the project root or the 源码 directory:
    python test/capture_screenshots.py

The script uses the locally installed Chrome. Override the executable or
target URL with CHROME_EXE / LINEAGE_URL environment variables if needed.
"""

import os
import sys
from pathlib import Path

# This directory contains inspect.py, which would otherwise shadow the
# standard-library module used by Playwright's asyncio import chain.
SCRIPT_DIR = Path(__file__).resolve().parent
sys.path = [p for p in sys.path if Path(p or ".").resolve() != SCRIPT_DIR]

from playwright.sync_api import sync_playwright

ROOT = SCRIPT_DIR.parent
OUT = ROOT / "docs" / "screenshots"
BASE = os.environ.get(
    "LINEAGE_URL",
    "http://localhost:8080/db2look-lineage",
).rstrip("/")

CHROME = os.environ.get(
    "CHROME_EXE",
    r"C:\Program Files\Google\Chrome\Application\chrome.exe",
)

TABS = [
    ("overview", "01-overview.png", 350),
    ("tablegraph", "02-table-graph.png", 1000),
    ("fieldgraph", "03-field-graph.png", 1000),
    ("columns", "04-columns.png", 350),
    ("usage", "05-usage.png", 350),
    ("sql", "06-sql.png", 350),
    ("impact", "07-impact.png", 350),
    ("report", "08-report.png", 350),
]

FOCUS = "DWD.DWD_LN_ASSET_LEDGER_DTL"
URL = (
    f"{BASE}/?ds=demo&name={FOCUS}&depth=10&dir=both&tab=overview"
)

def clean_page(page):
    page.evaluate(
        """() => {
            window.scrollTo(0, 0);
            const toast = document.querySelector('#toast');
            if (toast) toast.classList.remove('show');
            const menu = document.querySelector('#nodeMenu');
            if (menu) menu.classList.remove('show');
        }"""
    )


def main():
    OUT.mkdir(parents=True, exist_ok=True)
    for old in OUT.glob("*.png"):
        old.unlink()

    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(
            executable_path=CHROME,
            headless=True,
            args=["--disable-gpu", "--force-device-scale-factor=1"],
        )
        page = browser.new_page(
            viewport={"width": 1680, "height": 1000},
            device_scale_factor=1,
        )
        # The demo dataset is created on demand; initialize it before opening
        # the deep link after a fresh Tomcat restart.
        demo = page.request.get(f"{BASE}/api/demo", timeout=60_000)
        if not demo.ok:
            raise RuntimeError(f"demo API failed: HTTP {demo.status}")
        page.goto(URL, wait_until="networkidle", timeout=90_000)
        page.wait_for_selector(".tab.active", timeout=30_000)
        page.wait_for_function(
            "() => { const el = document.querySelector('#loading'); "
            "return el && !el.classList.contains('show'); }",
            timeout=30_000,
        )
        page.wait_for_timeout(700)
        clean_page(page)

        for tab, filename, delay in TABS:
            page.locator(f'.tab[data-tab="{tab}"]').click()
            page.wait_for_timeout(delay)
            clean_page(page)
            page.wait_for_timeout(120)
            page.screenshot(path=str(OUT / filename), full_page=False)
            print(f"captured {filename}")

        # Capture the new right-click copy menu on the table graph.
        page.locator('.tab[data-tab="tablegraph"]').click()
        page.wait_for_timeout(900)
        clean_page(page)
        node = page.locator("#tableGraphBox .node-card").filter(has_text=FOCUS).first
        box = node.bounding_box()
        if not box:
            raise RuntimeError("focus node is not visible in table graph")
        page.mouse.click(
            box["x"] + box["width"] / 2,
            box["y"] + box["height"] / 2,
            button="right",
        )
        page.wait_for_selector("#nodeMenu.show", timeout=5_000)
        page.wait_for_timeout(250)
        page.screenshot(path=str(OUT / "09-node-menu.png"), full_page=False)
        print("captured 09-node-menu.png")

        browser.close()


if __name__ == "__main__":
    main()
