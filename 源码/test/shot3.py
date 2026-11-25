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
    pg.wait_for_timeout(1200)
    def shot(name):
        pg.evaluate("()=>{const t=document.querySelector('.toast'); if(t) t.style.display='none';}")
        pg.screenshot(path=f"shots/{name}.png")
    for tab,name in [("overview","overview"),("tablegraph","tablegraph2"),("fieldgraph","fieldgraph2"),("columns","columns"),("usage","usage"),("sql","sql"),("impact","impact"),("report","report")]:
        pg.click(f'.tab[data-tab="{tab}"]'); pg.wait_for_timeout(1200 if 'graph' in tab else 250)
        shot(name)
    # toggle horizontal layout
    pg.click('.tab[data-tab="tablegraph"]'); pg.wait_for_timeout(300)
    pg.click('.graph-tools button:has-text("横/纵")'); pg.wait_for_timeout(700)
    shot("tablegraph_h")
    # field focus BOOK_BAL
    pg.click('.tab[data-tab="columns"]'); pg.wait_for_timeout(200)
    pg.click('button[data-col="BOOK_BAL"]'); pg.wait_for_timeout(1200)
    shot("field_focus")
    # search suggest
    pg.fill('#q','资产'); pg.wait_for_timeout(800); shot("search")
    print("errors:",[e for e in errs if '404' not in e])
    b.close()
