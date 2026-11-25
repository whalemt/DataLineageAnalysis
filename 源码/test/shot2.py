import json, urllib.request
from playwright.sync_api import sync_playwright
base="http://localhost:18090/db2look-lineage"
ds=json.loads(urllib.request.urlopen(base+"/api/demo").read().decode())["id"]
with sync_playwright() as p:
    b=p.chromium.launch(executable_path="/usr/local/bin/chromium",args=["--no-sandbox"])
    pg=b.new_page(viewport={"width":1680,"height":1000})
    errs=[]
    pg.on("pageerror",lambda e: errs.append(str(e)))
    pg.on("console",lambda m: errs.append(m.type+":"+m.text) if m.type=="error" else None)
    pg.goto(f"{base}/?ds={ds}&name=DWD.DWD_LN_ASSET_LEDGER_DTL&depth=10&dir=both",wait_until="networkidle")
    pg.wait_for_timeout(900)
    for tab,name in [("tablegraph","tablegraph2"),("fieldgraph","fieldgraph2"),("usage","usage"),("sql","sql"),("impact","impact"),("report","report")]:
        pg.click(f'.tab[data-tab="{tab}"]'); pg.wait_for_timeout(800 if 'graph' in tab else 250)
        pg.screenshot(path=f"shots/{name}.png")
    # field focus
    pg.click('.tab[data-tab="columns"]'); pg.wait_for_timeout(200)
    pg.click('tbody tr:nth-child(5) button[data-col]'); pg.wait_for_timeout(900)
    pg.screenshot(path="shots/field_focus.png")
    print("errors:",[e for e in errs if '404' not in e])
    b.close()
