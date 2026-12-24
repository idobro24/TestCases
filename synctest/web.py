"""Второе устройство: веб-версия с постоянным профилем. web.py <шаг>"""
import sys,json
from playwright.sync_api import sync_playwright
F='http://localhost:8300';step=sys.argv[1];arg=sys.argv[2] if len(sys.argv)>2 else ''
with sync_playwright() as p:
  c=p.chromium.launch_persistent_context('/tmp/webdev',headless=True,viewport={'width':390,'height':844});g=c.new_page();er=[];g.on('pageerror',lambda e:er.append(str(e)))
  g.route('**/cdnjs.cloudflare.com/**',lambda r:r.abort())
  g.route('**/*.googleapis.com/**',lambda r:r.fulfill(response=c.request.fetch(F+'/'+r.request.url.split('/',3)[3],method='POST',headers={k:v for k,v in r.request.headers.items() if k in('authorization','content-type')},data=r.request.post_data_buffer)))
  g.goto('http://localhost:8301/')
  cl=lambda t:g.locator('#ov button',has_text=t).first.click()
  def login():
    g.click('[data-a=more]');cl('Синхронизация');g.fill('#cm','i.dobro24@gmail.com');g.fill('#cw','secret1');cl('Войти')
  sync="(async()=>{while(yBusy)await new Promise(r=>setTimeout(r,20));await syncNow(true);while(yBusy)await new Promise(r=>setTimeout(r,20));if(yErr)throw Error(yErr)})()"
  if step=='seed': # iPhone: кейсы заполнены здесь
    g.evaluate("localStorage.clear()");g.evaluate(arg);g.reload()
  elif step=='upload':login();g.wait_for_selector('text=/Синхронизировать этот проект|отдельно/');g.locator('#ov button',has_text='этот проект').first.click();g.wait_for_selector('text=Отключить на этом')
  elif step=='connect':login();cl('Подключить');g.wait_for_selector('text=/Соединить с|Отключить на этом/');g.locator('text=Соединить с').count() and cl('Соединить с');g.wait_for_selector('text=Отключить на этом')
  elif step=='run':g.evaluate(sync);g.evaluate(arg);g.evaluate(sync)
  elif step=='sync':g.evaluate(sync)
  print(json.dumps(g.evaluate("""()=>{const p=project();return{name:p.name,tabs:blocks().map(b=>b.name),secs:secs().map(s=>[s.name,D.blocks.find(b=>b.id===s.block)?.name??'']),cases:cases().map(c=>[c.number,c.title,c.desc,c.steps.join('~'),c.pr,c.st,c.bug,c.bug?c.bugText:'',secName(c.sec)])}}"""),ensure_ascii=False,separators=(',',':')))
  if er:print(er,file=sys.stderr);sys.exit(1)
  c.close()
