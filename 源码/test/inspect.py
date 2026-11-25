import json,urllib.request
from playwright.sync_api import sync_playwright
base="http://localhost:18090/db2look-lineage"
ds=json.loads(urllib.request.urlopen(base+"/api/demo").read().decode())["id"]
with sync_playwright() as p:
  b=p.chromium.launch(executable_path="/usr/local/bin/chromium",args=["--no-sandbox"])
  pg=b.new_page(viewport={"width":1680,"height":1000})
  pg.goto(f"{base}/?ds={ds}&name=DWD.DWD_LN_ASSET_LEDGER_DTL&depth=10&dir=both",wait_until="networkidle")
  pg.click('.tab[data-tab="fieldgraph"]');pg.wait_for_timeout(800)
  res=pg.evaluate("""() => {
    const paths=[...document.querySelectorAll('#fieldGraphBox .edge')].map(p=>({d:p.getAttribute('d'),len:p.getTotalLength(),from:p.getAttribute('data-from'),to:p.getAttribute('data-to')}));
    return paths.filter(p=>p.len>250).map(p=>({len:Math.round(p.len),from:p.from,to:p.to,d:p.d}));
  }""")
  for r in res: print(r)
  b.close()
