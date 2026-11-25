import json,urllib.request
from playwright.sync_api import sync_playwright
base="http://localhost:18090/db2look-lineage"
ds=json.loads(urllib.request.urlopen(base+"/api/demo").read().decode())["id"]
with sync_playwright() as p:
  b=p.chromium.launch(executable_path="/usr/local/bin/chromium",args=["--no-sandbox"])
  pg=b.new_page(viewport={"width":1680,"height":1000})
  pg.goto(f"{base}/?ds={ds}&name=DWD.DWD_LN_ASSET_LEDGER_DTL&depth=10&dir=both",wait_until="networkidle")
  pg.click('.tab[data-tab="fieldgraph"]');pg.wait_for_timeout(800)
  res=pg.evaluate("""() => [...document.querySelectorAll('#fieldGraphBox .node-card')].map(n=>({id:n.getAttribute('data-id'),t:n.getAttribute('transform')}))""")
  for r in res[:8]: print(r)
  b.close()
