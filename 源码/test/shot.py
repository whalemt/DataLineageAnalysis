import json, urllib.request
from playwright.sync_api import sync_playwright

base = "http://localhost:18090/db2look-lineage"
ds = json.loads(urllib.request.urlopen(base + "/api/demo").read().decode())["id"]

with sync_playwright() as p:
    b = p.chromium.launch(executable_path="/usr/local/bin/chromium", args=["--no-sandbox"])
    pg = b.new_page(viewport={"width": 1680, "height": 1000}, device_scale_factor=1)
    errors = []
    pg.on("console", lambda m: errors.append(m.type + ": " + m.text) if m.type in ("error",) else None)
    pg.on("pageerror", lambda e: errors.append("PAGEERROR: " + str(e)))
    pg.goto(f"{base}/?ds={ds}&name=DWD.DWD_LN_ASSET_LEDGER_DTL&depth=10&dir=both", wait_until="networkidle")
    pg.wait_for_timeout(1200)
    pg.screenshot(path="shots/overview.png", full_page=False)
    pg.click('.tab[data-tab="tablegraph"]')
    pg.wait_for_timeout(900)
    pg.screenshot(path="shots/tablegraph.png", full_page=False)
    pg.click('.tab[data-tab="fieldgraph"]')
    pg.wait_for_timeout(900)
    pg.screenshot(path="shots/fieldgraph.png", full_page=False)
    pg.click('.tab[data-tab="columns"]')
    pg.wait_for_timeout(400)
    pg.screenshot(path="shots/columns.png", full_page=False)
    print("errors:", errors)
    print("title:", pg.title())
    print("focus:", pg.inner_text("#focusName"))
    b.close()
