// Local room fixture. This exercises the shipped page, its CSP and the actual WebGL renderer.
const {chromium} = require('playwright');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const http = require('node:http');
const root = path.resolve(__dirname, '../android/app/src/main/assets');
const asset = name => fs.readFileSync(path.join(root, name), 'utf8');
const output = path.resolve(__dirname, '../android/app/build/reports/milkdrop');
const scripts = ['engine','presets','player'].map(x=>asset('milkdrop/'+x+'.js')).join('\n;\n');
const policy = "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; img-src 'self' data:";
let loads=0, samples=0, playing=true;
const problems=[];
const server=http.createServer((request,response)=>{
  const route=new URL(request.url,'http://localhost').pathname;
  function send(type,body) {
    response.writeHead(200,{'Content-Security-Policy':policy,'Content-Type':type+'; charset=utf-8','Cache-Control':'no-store'});
    response.end(body);
  }
  if(route==='/display') return send('text/html',asset('display/index.html'));
  if(route==='/room-library.js') return send('application/javascript',asset('room/library.js'));
  if(route==='/milkdrop.js') {
    loads++;
    if(request.headers.authorization) problems.push('credentials on static script');
    return send('application/javascript',scripts);
  }
  if(route.startsWith('/v1/') && request.headers.authorization!=='Bearer local-fixture') problems.push('unpaired '+route);
  if(request.method!=='GET') problems.push('unexpected write');
  let data={};
  if(route==='/v1/now-playing') data={song:{id:'sample',title:'Night Ferry',artist:'Low Tide',album:'Harbour',duration:218},isPlaying:playing,position:45};
  if(route==='/v1/queue') data=[];
  if(route==='/v1/acquisition/requests') data={items:[]};
  if(route==='/v1/picks') data={shelves:[]};
  if(route==='/v1/display/levels') {
    samples++;
    data=Array.from({length:8},(_,j)=>.5+.47*Math.sin(samples+j));
  }
  send('application/json',JSON.stringify(data));
});
(async()=>{
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  const origin='http://127.0.0.1:'+server.address().port;
  const browser=await chromium.launch({executablePath:process.env.CHROMIUM_PATH,headless:true,
    args:['--enable-unsafe-swiftshader','--use-angle=swiftshader']});
  try {
    const page=await browser.newPage({viewport:{width:960,height:540}});
    page.setDefaultTimeout(25000);
    page.on('pageerror',error=>problems.push(error.message));
    page.on('console',msg=>{if(msg.type()==='error')problems.push(msg.text().slice(0,180));});
    page.on('request',r=>{if(!r.url().startsWith(origin+'/') && !r.url().startsWith('data:'))problems.push('unexpected external request');});
    await page.goto(origin+'/display#cap=local-fixture');
    await page.getByText('Night Ferry',{exact:true}).first().waitFor();
    assert.equal(loads,0);
    await page.locator('#show-milk').click();
    await page.waitForFunction(()=>!document.querySelector('#milk-next').disabled);
    await page.waitForFunction(()=>document.querySelector('#milk-track').textContent.includes('Low Tide'));
    assert.equal(await page.evaluate(()=>window.HarmonicastMilk.count),87);
    assert.equal(loads,1);
    const title=()=>page.locator('#milk-name').textContent();
    const first=await title();
    assert(first && !first.includes('Loading'));
    await page.keyboard.press('ArrowRight');
    assert.notEqual(await title(),first);
    await page.waitForTimeout(1200);
    assert(samples>0);
    assert.equal(await page.locator('#milk canvas').count(),1);
    fs.mkdirSync(output,{recursive:true});
    await page.mouse.move(450,345);
    await page.screenshot({path:path.join(output,'display.png')});
    await page.keyboard.press('Escape');
    await page.locator('#milk canvas').waitFor({state:'detached'});
    await page.waitForTimeout(400);
    const stopped=samples;
    await page.waitForTimeout(550);
    assert.equal(samples,stopped);
    await page.emulateMedia({reducedMotion:'reduce'});
    await page.locator('#show-milk').click();
    await page.waitForFunction(()=>!document.querySelector('#milk-next').disabled);
    await page.waitForTimeout(800);
    assert.equal(samples,stopped);
    assert.equal(loads,1);
    await page.locator('#milk-close').click();
    await page.locator('#milk canvas').waitFor({state:'detached'});
    assert.deepEqual(problems,[]);
    console.log('PASS: paired display, 87 local presets, WebGL, preset change, close, reduced motion, no outside requests or player writes.');
  } finally { await browser.close(); }
})().catch(e=>{console.error(e);process.exitCode=1;}).finally(()=>server.close());
