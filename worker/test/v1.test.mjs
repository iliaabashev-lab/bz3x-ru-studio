// Тесты воркера Toy без сети: fetch подменяется, Gemini, ЦБ, новости и Википедия отвечают заготовками.
// Каждый тест проходит на исходнике и на обеих собранных копиях (для вставки и для набора с клавиатуры), каждый раз на
// свежем экземпляре модуля: очередь моделей, счётчики и победитель живут в памяти модуля.
import test from 'node:test';
import assert from 'node:assert/strict';

const FILES=['../index.js'];
const TOKEN='test-token-0123456789abcdef';
const ENV={GEMINI_KEY:'test-key',TOY_TOKEN:TOKEN};
const MODELS=['gemini-3-flash','gemini-3-flash-lite','gemma-4-26b-a4b-it'];
let serial=0;
const load=async file=>(await import(new URL(file+'?i='+(++serial),import.meta.url))).default;

// Подмена сети. gen(model, body) → {text} или {status}; возвращает журнал запросов.
function net(o={}){const calls=[];
 globalThis.fetch=async(input,init={})=>{const u=String(input),body=typeof init.body==='string'?JSON.parse(init.body):null;calls.push({u,body});
  if(u.includes('/v1beta/models?'))return Response.json({models:(o.models||MODELS).map(m=>({name:'models/'+m,supportedGenerationMethods:['generateContent']}))});
  if(u.includes(':generateContent')){const model=u.split('/models/')[1].split(':')[0],r=o.gen?o.gen(model,body):{text:'{"say":"Да.","actions":[]}'};
   if(r.status)return new Response('{}',{status:r.status});
   return Response.json({candidates:[{content:{parts:[{text:r.text}]}}]});}
  if(u.includes('cbr-xml-daily'))return o.cbr?Response.json(o.cbr):new Response('',{status:500});
  if(u.includes('wikipedia.org'))return Response.json(o.wiki||{});
  const text=u.includes('bing.com/news/')?o.bn:u.includes('bing.com/search')?o.bw:u.includes('lite.duckduckgo.com')?o.dl:(o.pages||{})[u.split('?')[0]];
  return new Response(text||'',{status:text?200:404});};
 return calls;}
const rssOf=list=>'<rss><channel>'+list.map(x=>'<item><title>'+x.t+'</title><link>'+(x.u||'https://news.example/'+encodeURIComponent(x.t))+'</link><description>'+(x.s||'')+'</description>'+(x.d?'<pubDate>'+x.d+'</pubDate>':'')+(x.src?'<News:Source>'+x.src+'</News:Source>':'')+'</item>').join('')+'</channel></rss>';
const liteOf=list=>'<table>'+list.map(x=>'<tr><td><a rel="nofollow" href="'+x.u+'" class=\'result-link\'>'+x.t+'</a></td></tr><tr><td class=\'result-snippet\'>'+x.s+'</td></tr>').join('')+'</table>';

function req(path,body,{token=TOKEN,client='toy-android/0.1',device='dev-0001-abcd',ip='10.0.0.1',method='POST',raw}={}){
 const h={'Content-Type':'application/json','CF-Connecting-IP':ip};
 if(client)h['X-Toy-Client']=client;if(token)h.Authorization='Bearer '+token;if(device)h['X-Device-Id']=device;
 return new Request('https://toy.example'+path,{method,headers:h,body:method==='POST'?(raw??JSON.stringify(body)):undefined});}
const call=async(w,r,env=ENV)=>{const res=await w.fetch(r,env);return {status:res.status,body:await res.json()};};
const ask=(text,context={})=>({messages:[{role:'user',text}],context});
// Текст, который ушёл в модель: у Gemma подсказка — первое сообщение, у Gemini — systemInstruction.
const sent=calls=>calls.filter(c=>c.u.includes(':generateContent')).map(c=>JSON.stringify(c.body)).join('\n');
const words=s=>s.split(' ').filter(Boolean).length;

for(const file of FILES){
 const t=(name,fn)=>test(file.replace('../','')+': '+name,fn);

 t('health без ключа приложения показывает только общее состояние и очередь моделей',async()=>{net();const w=await load(file);
  const pub=await call(w,new Request('https://toy.example/health'));
  assert.equal(pub.status,200);assert.deepEqual(pub.body,{ok:true,v:1,key:true,toy:true,prompt:'built-in',chat:['gemini-3-flash-lite','gemma-4-26b-a4b-it','gemini-3-flash']});
  const bare=await call(w,new Request('https://toy.example/health'),{});
  assert.deepEqual(bare.body,{ok:true,v:1,key:false,toy:false,prompt:'built-in'});
  const priv=await call(w,req('/health',null,{method:'GET'}));
  assert.deepEqual(priv.body.chat,['gemini-3-flash-lite','gemma-4-26b-a4b-it','gemini-3-flash'],'первой быстрая Flash-Lite, за ней Gemma с большой квотой');
  assert.equal(priv.body.models,3);assert.equal(typeof priv.body.stat,'object');assert.deepEqual(priv.body.all,MODELS,'ключу виден полный список моделей');
  const own=await call(w,new Request('https://toy.example/health'),{...ENV,TOY_PROMPT:'П'.repeat(250)});
  assert.equal(own.body.prompt,'env');
  net({models:['gemini-2.0-flash-lite','gemma-3-1b-it','gemini-flash-lite-latest','gemma-3-27b-it','gemini-3.5-flash-lite','gemma-3-4b-it','gemini-2.5-flash-lite','gemma-4-26b-a4b-it','gemma-3n-e4b-it','gemini-3.1-flash-lite','gemma-3-12b-it','gemini-flash-latest']});
  const many=await call(await load(file),new Request('https://toy.example/health'));
  assert.deepEqual(many.body.chat,['gemini-flash-lite-latest','gemini-3.5-flash-lite','gemma-4-26b-a4b-it','gemini-3.1-flash-lite','gemini-2.5-flash-lite','gemini-2.0-flash-lite','gemma-3-12b-it','gemma-3-27b-it','gemini-flash-latest'],
   'все Flash-Lite и крупные Gemma: у каждой своя квота; Gemma 1B, 4B и 3n в очередь не идут');});

 t('доступ: нужен заголовок приложения, верный токен и номер устройства',async()=>{net();const w=await load(file),q=ask('привет');
  assert.equal((await call(w,req('/',q,{client:''}))).body.error,'client');
  const noTok=await call(w,req('/',q),{GEMINI_KEY:'k'});assert.equal(noTok.status,503);assert.equal(noTok.body.error,'no-token');
  const bad=await call(w,req('/',q,{token:'wrong-token-0123456789abcdef'}));assert.equal(bad.status,401);assert.equal(bad.body.error,'token');
  const shortTok=await call(w,req('/',q,{token:TOKEN.slice(0,-1)}));assert.equal(shortTok.status,401);
  const dev=await call(w,req('/',q,{device:'abc'}));assert.equal(dev.status,400);assert.equal(dev.body.error,'device');
  const site=await call(w,new Request('https://toy.example/',{method:'POST',headers:{Origin:'https://iliaabashev-lab.github.io','Content-Type':'application/json'},body:JSON.stringify(q)}));
  assert.equal(site.status,401);});

 t('подбор токена: после 20 неудачных попыток с одного IP — 429',async()=>{net();const w=await load(file);let last;
  for(let i=0;i<21;i++)last=await call(w,req('/',ask('x'),{token:'guess-'+i+'-0123456789',ip:'10.9.9.9'}));
  assert.equal(last.status,429);assert.equal(last.body.error,'too-many');
  assert.equal((await call(w,req('/',ask('x'),{ip:'10.9.9.9'}))).status,200);});

 t('диалог: составная команда, контекст машины уходит в модель',async()=>{
  const calls=net({gen:()=>({text:'{"say":"Ставлю 22 градуса и включаю подогрев руля.","actions":[{"type":"climate","target":"temp","value":22},{"type":"seat_heat","target":"Wheel","value":"2"}]}'})});
  const w=await load(file);
  const r=await call(w,req('/',ask('Той, поставь 22 градуса и включи подогрев руля',{date:'7 декабря 2026, 14:05',telemetry:{speed:54,battery:71,range:310,outside:-12.4,lat:58.13934,lon:52.65841,city:'Глазов',track:'Кино — Группа крови'},features:['climate','seat_heat','navigate','media'],recent:{place:'АЗС Лукойл'}})));
  assert.equal(r.status,200);assert.equal(r.body.v,1);
  // Уровень подогрева водитель не называл: число модели выброшено, машина возьмёт своё.
  assert.deepEqual(r.body.actions,[{type:'climate',target:'temp',value:22},{type:'seat_heat',target:'wheel'}]);
  assert.deepEqual(r.body.action,r.body.actions[0]);assert.deepEqual(r.body.dropped,[]);assert.deepEqual(r.body.unsure,[]);assert.deepEqual(r.body.extra,[]);
  assert.equal(r.body.say,'','о результате команд говорит машина после выполнения');assert.equal(r.body.m,'gemini-3-flash-lite');
  const s=sent(calls);
  for(const part of ['Ты Той (Toy)','Сейчас: 7 декабря 2026, 14:05.','скорость, км/ч 54','запас хода, км 310','за бортом, °C -12.4','город Глазов','сейчас играет Кино — Группа крови','Машина около точки 58.14, 52.66','Недавно упоминали: место «АЗС Лукойл»','Доступно в машине: climate (климат), seat_heat (подогрев), navigate (навигация), media (музыка), web (поиск в интернете).'])
   assert.ok(s.includes(part),'нет в подсказке: '+part);
  assert.ok(!s.includes('58.139'),'точные координаты ушли в модель');});

 t('недоступная функция: действие отброшено, ответ честный',async()=>{
  net({gen:()=>({text:'{"say":"Включаю подогрев и строю маршрут домой.","actions":[{"type":"seat_heat","target":"driver","value":3},{"type":"navigate","text":"дом"}]}'})});
  const w=await load(file),r=await call(w,req('/',ask('погрей сиденье и поехали домой',{features:['navigate']})));
  assert.deepEqual(r.body.actions,[{type:'navigate',text:'дом'}]);assert.deepEqual(r.body.dropped,['seat_heat']);
  assert.equal(r.body.say,'Недоступно в этой машине: подогрев.');
  const only=net({gen:()=>({text:'{"say":"Включаю кондиционер.","actions":[{"type":"climate","target":"ac"}]}'})});
  const w2=await load(file),r2=await call(w2,req('/',ask('включи кондиционер',{features:[]})));
  assert.deepEqual(r2.body.actions,[]);assert.equal(r2.body.say,'Недоступно в этой машине: климат.');assert.ok(sent(only).includes('Доступно в машине: web (поиск в интернете).'));});

 t('без списка функций действия не отбрасываются, а поиск в интернете доступен всегда',async()=>{
  net({gen:()=>({text:'{"say":"Сейчас посмотрю.","actions":[{"type":"web","text":"новости Глазов сегодня"},{"type":"volume","target":"down"}]}'})});
  const w=await load(file),r=await call(w,req('/',ask('что нового в Глазове и сделай потише')));
  assert.deepEqual(r.body.actions.map(a=>a.type),['web','volume']);assert.deepEqual(r.body.dropped,[]);
  net({gen:()=>({text:'{"say":"Сейчас посмотрю.","actions":[{"type":"web","text":"курс доллара"}]}'})});
  const w2=await load(file),r2=await call(w2,req('/',ask('какой курс доллара',{features:['media']})));
  assert.deepEqual(r2.body.actions,[{type:'web',text:'курс доллара'}]);});

 t('точность команд: лишнее выбрасывается, цель и числа только со слов водителя',async()=>{
  const run=async(said,actions,messages)=>{net({gen:()=>({text:JSON.stringify({say:'Готово.',actions})})});const w=await load(file);
   return (await call(w,req('/',messages?{messages}:ask(said)))).body;};
  let r=await run('сделай потише',[{type:'volume',target:'down'},{type:'climate',target:'temp',value:22}]);
  assert.deepEqual(r.actions,[{type:'volume',target:'down'}]);assert.deepEqual(r.extra,['climate']);assert.deepEqual(r.unsure,[]);assert.equal(r.say,'');
  r=await run('поставь 22 градуса',[{type:'climate',target:'temp',value:24}]);
  assert.deepEqual(r.actions,[]);assert.deepEqual(r.unsure,['climate']);assert.equal(r.say,'Не понял точно: климат. Повторите, пожалуйста.');
  r=await run('поставь двадцать два градуса',[{type:'climate',target:'temp',value:22}]);assert.deepEqual(r.actions,[{type:'climate',target:'temp',value:22}]);
  r=await run('мне холодно',[{type:'climate',target:'temp',value:25}]);assert.deepEqual(r.actions,[{type:'climate',target:'warmer'}],'число 25 водитель не называл');
  r=await run('сделай на 2 градуса прохладнее',[{type:'climate',target:'cooler',value:2}]);assert.deepEqual(r.actions,[{type:'climate',target:'cooler',value:2}]);
  r=await run('сделай прохладнее',[{type:'climate',target:'cooler',value:3}]);assert.deepEqual(r.actions,[{type:'climate',target:'cooler'}]);
  r=await run('включи подогрев сиденья',[{type:'seat_heat',target:'wheel',value:2}]);assert.deepEqual(r.actions,[]);assert.deepEqual(r.unsure,['seat_heat']);
  r=await run('включи подогрев сиденья',[{type:'seat_heat'}]);assert.deepEqual(r.actions,[{type:'seat_heat',target:'driver'}]);
  r=await run('подогрев пассажира на тройку',[{type:'seat_heat',target:'passenger',value:3}]);assert.deepEqual(r.actions,[{type:'seat_heat',target:'passenger',value:3}]);
  r=await run('подогрев пассажира на тройку',[{type:'seat_heat',target:'passenger',value:2}]);assert.deepEqual(r.unsure,['seat_heat']);
  r=await run('подогрев руля на максимум',[{type:'seat_heat',target:'wheel'}]);assert.deepEqual(r.actions,[{type:'seat_heat',target:'wheel',value:3}]);
  r=await run('выключи подогрев руля',[{type:'seat_heat',target:'wheel',value:2}]);assert.deepEqual(r.actions,[{type:'seat_heat',target:'wheel',value:0}]);
  r=await run('выключи кондиционер',[{type:'climate',target:'ac',value:1}]);assert.deepEqual(r.actions,[{type:'climate',target:'ac',value:0}]);
  r=await run('выключи кондиционер',[{type:'climate',target:'off'}]);assert.deepEqual(r.actions,[{type:'climate',target:'ac',value:0}],'кондиционер не равен всему климату: выключается только он');
  r=await run('позвони маме',[{type:'call',text:'Мама'}]);assert.deepEqual(r.actions,[{type:'call',text:'Мама'}]);
  r=await run('позвони',[{type:'call',text:'Петя'}]);assert.deepEqual(r.unsure,['call'],'контакт не придуман');
  r=await run('поехали домой',[{type:'navigate',text:'дом'}]);assert.deepEqual(r.actions,[{type:'navigate',text:'дом'}]);
  r=await run('поехали домой',[{type:'navigate',target:'yandex',text:'дом'}]);assert.deepEqual(r.actions,[{type:'navigate',text:'дом'}],'навигатор не назван — откроется выбранный в машине');
  r=await run('поехали домой через Яндекс',[{type:'navigate',text:'дом'}]);assert.deepEqual(r.actions,[{type:'navigate',text:'дом',target:'yandex'}],'назван — ставится, даже если модель пропустила');
  r=await run('проложи в 2ГИС до работы',[{type:'navigate',target:'2gis',text:'работа'}]);assert.deepEqual(r.actions,[{type:'navigate',target:'2gis',text:'работа'}]);
  r=await run('проложи через два гис до работы',[{type:'navigate',target:'yandex',text:'работа'}]);assert.deepEqual(r.actions,[{type:'navigate',target:'2gis',text:'работа'}],'назван другой навигатор');
  r=await run('включи Яндекс Музыку и поехали домой',[{type:'navigate',target:'yandex',text:'дом'}]);assert.deepEqual(r.actions,[{type:'navigate',text:'дом'}],'Яндекс Музыка — не навигатор');
  r=await run('поехали в Ашан',[{type:'navigate',text:'Ашан'}]);assert.equal(r.actions.length,1);
  r=await run('поехали',[{type:'navigate',text:'Пятёрочка'}]);assert.deepEqual(r.unsure,['navigate']);
  r=await run('включи Кино',[{type:'media',target:'play',text:'Кино'}]);assert.equal(r.actions.length,1);
  r=await run('включи подогрев руля',[{type:'seat_heat',target:'wheel'},{type:'media',target:'play',text:'радио'}]);
  assert.deepEqual(r.actions,[{type:'seat_heat',target:'wheel'}]);assert.deepEqual(r.extra,['media']);
  r=await run('сделай погромче',[{type:'volume',target:'set',value:80}]);assert.deepEqual(r.unsure,['volume']);
  r=await run('',[{type:'climate',target:'temp',value:23}],[{role:'user',text:'поставь 22 градуса'},{role:'model',text:'Готово.'},{role:'user',text:'а теперь 23'}]);
  assert.deepEqual(r.actions,[{type:'climate',target:'temp',value:23}],'продолжение разговора');
  r=await run('какая погода завтра',[{type:'weather',value:1}]);assert.deepEqual(r.actions,[{type:'weather',value:1}]);assert.equal(r.say,'');
  r=await run('какой курс доллара',[{type:'web',text:'курс доллара'}]);assert.equal(r.say,'Готово.','для поиска фразу говорит модель');});

 t('новые команды машины: окна, багажник, режимы, связь — цель и значение со слов водителя',async()=>{
  const run=async(said,actions)=>{net({gen:()=>({text:JSON.stringify({say:'',actions})})});const w=await load(file);return (await call(w,req('/',ask(said)))).body;};
  let r=await run('открой окно',[{type:'window',target:'all',value:100}]);assert.deepEqual(r.actions,[{type:'window',target:'driver',value:100}],'«окно» — водительское');
  r=await run('приоткрой окна',[{type:'window',value:50}]);assert.deepEqual(r.actions,[{type:'window',target:'all',value:20}]);
  r=await run('закрой окно пассажира',[{type:'window',target:'passenger',value:100}]);assert.deepEqual(r.actions,[{type:'window',target:'passenger',value:0}]);
  r=await run('открой окно на 30',[{type:'window',target:'driver'}]);assert.deepEqual(r.actions,[{type:'window',target:'driver',value:30}]);
  r=await run('открой багажник',[{type:'tailgate',target:'close'}]);assert.deepEqual(r.actions,[{type:'tailgate',target:'open'}]);
  r=await run('сделай потише',[{type:'volume',target:'down'},{type:'tailgate',target:'open'}]);assert.deepEqual(r.extra,['tailgate'],'багажник без просьбы не открывается');
  r=await run('включи спортивный режим',[{type:'drive',target:'sport'}]);assert.deepEqual(r.actions,[{type:'drive',target:'sport',value:1}]);
  r=await run('включи эко режим',[{type:'drive',target:'sport'}]);assert.deepEqual(r.unsure,['drive']);
  r=await run('посадка два',[{type:'seat',target:'memory',value:3}]);assert.deepEqual(r.actions,[{type:'seat',target:'memory',value:2}]);
  r=await run('выключи блютуз',[{type:'connect',target:'wifi',value:1}]);assert.deepEqual(r.actions,[{type:'connect',target:'bluetooth',value:0}]);
  r=await run('включи рециркуляцию',[{type:'climate',target:'recirc'}]);assert.deepEqual(r.actions,[{type:'climate',target:'recirc',value:1}]);
  r=await run('сделай экран ярче',[{type:'screen',target:'brighter',value:80}]);assert.deepEqual(r.actions,[{type:'screen',target:'brighter'}]);
  r=await run('включи подсветку',[{type:'lights',target:'ambient'}]);assert.deepEqual(r.actions,[{type:'lights',target:'ambient',value:1}]);});

 t('зеркала, замки, шторка, лючок, вентиляция, обдув, автоудержание и выученные команды — со слов водителя',async()=>{
  const run=async(said,actions,context={})=>{net({gen:()=>({text:JSON.stringify({say:'',actions})})});const w=await load(file);return (await call(w,req('/',ask(said,context)))).body;};
  let r=await run('сложи зеркала',[{type:'mirrors',target:'unfold'}]);assert.deepEqual(r.actions,[{type:'mirrors',target:'fold'}]);
  r=await run('включи обогрев зеркал',[{type:'mirrors',target:'heat'}]);assert.deepEqual(r.actions,[{type:'mirrors',target:'heat',value:1}]);
  r=await run('закрой машину',[{type:'lock',target:'unlock'}]);assert.deepEqual(r.actions,[{type:'lock',target:'lock'}]);
  r=await run('сделай потише',[{type:'volume',target:'down'},{type:'lock',target:'unlock'}]);assert.deepEqual(r.extra,['lock'],'двери без просьбы не отпираются');
  r=await run('открой шторку',[{type:'sunshade',target:'close'}]);assert.deepEqual(r.actions,[{type:'sunshade',target:'open'}]);
  r=await run('открой люк',[{type:'sunshade',target:'open'}]);assert.deepEqual(r.actions,[{type:'sunshade',target:'open'}],'люк — это шторка крыши');
  r=await run('закрой люк',[{type:'sunshade',target:'open'}]);assert.deepEqual(r.actions,[{type:'sunshade',target:'close'}]);
  // Разговорные слова водителя: функция узнаётся, действие не выбрасывается как непрошеное.
  for(const [said,a] of [['я замёрз',{type:'climate',target:'warmer'}],['включи кондер',{type:'climate',target:'ac',value:1}],['сделай погорячее',{type:'climate',target:'warmer'}],['закрой тачку',{type:'lock',target:'lock'}],['закрой от солнца',{type:'sunshade',target:'close'}],['открой крышку багажа',{type:'tailgate',target:'open'}],['включи амбиент',{type:'lights',target:'ambient',value:1}],['сделай рекуперацию сильнее, хочу ездить одной педалью',{type:'drive',target:'regen',value:2}],['покажи парковочную камеру',{type:'camera',target:'360',value:1}],['включи индукционную зарядку',{type:'charger',value:1}],['включи хотспот',{type:'connect',target:'hotspot',value:1}],['заглуши всё',{type:'volume',target:'mute'}],['вруби музон',{type:'media',target:'play'}],['включи подкаст',{type:'media',target:'play'}],['проветри салон',{type:'window',target:'all',value:20}]]){
   r=await run(said,[a]);assert.equal(r.actions.length,1,said+' → '+JSON.stringify(r));}
  r=await run('включи кондер',[{type:'climate',target:'on'}]);assert.deepEqual(r.actions,[{type:'climate',target:'ac',value:1}]);
  // Слова нет в словаре: безопасная команда выполняется, опасная — нет.
  r=await run('открой небо',[{type:'sunshade',target:'open'}]);assert.deepEqual(r.actions,[{type:'sunshade',target:'open'}],'безопасная команда своими словами');
  r=await run('открой небо',[{type:'tailgate',target:'open'}]);assert.deepEqual(r.actions,[],'багажник без слов водителя не открывается');
  r=await run('открой небо',[{type:'sunshade',target:'open'},{type:'lights',target:'ambient',value:1}]);assert.deepEqual(r.actions,[],'две команды без слов водителя не проходят');
  r=await run('закрой окно',[{type:'sunshade',target:'close'}]);assert.deepEqual(r.actions,[],'водитель назвал окно, шторка не подменяет его');
  r=await run('открой лючок зарядки',[{type:'charge_port',target:'open'}]);assert.deepEqual(r.actions,[{type:'charge_port',target:'open'}]);
  r=await run('включи вентиляцию сиденья на 2',[{type:'seat_vent',value:3}]);assert.deepEqual(r.actions,[{type:'seat_vent',target:'driver',value:2}]);
  r=await run('выключи вентиляцию пассажира',[{type:'seat_vent',target:'passenger',value:2}]);assert.deepEqual(r.actions,[{type:'seat_vent',target:'passenger',value:0}]);
  r=await run('дуй в ноги',[{type:'climate',target:'direction',text:'face'}]);assert.deepEqual(r.actions,[{type:'climate',target:'direction',text:'feet'}]);
  r=await run('включи обогрев заднего стекла',[{type:'climate',target:'defrost'}]);assert.deepEqual(r.actions,[{type:'climate',target:'rear_defrost',value:1}]);
  r=await run('выключи автоудержание',[{type:'drive',target:'hold',value:1}]);assert.deepEqual(r.actions,[{type:'drive',target:'hold',value:0}]);
  const ctx={features:['climate','volume','custom'],taught:['Включи массаж!','сложи зеркала']};
  r=await run('сделай массаж спины',[{type:'custom',target:'включи массаж'}],ctx);assert.deepEqual(r.actions,[{type:'custom',target:'включи массаж'}]);
  r=await run('сделай массаж',[{type:'custom',target:'включи подогрев капота'}],ctx);assert.deepEqual(r.unsure,['custom'],'фразы нет в списке машины');
  r=await run('сделай потише',[{type:'volume',target:'down'},{type:'custom',target:'включи массаж'}],ctx);assert.deepEqual(r.extra,['custom']);
  r=await run('включи массаж',[{type:'custom',target:'включи массаж'}],{features:['climate']});assert.deepEqual(r.dropped,['custom'],'без выученных команд custom недоступен');
  const calls=net({gen:()=>({text:'{"say":"","actions":[]}'})});await call(await load(file),req('/',ask('привет',ctx)));
  assert.ok(sent(calls).includes('«включи массаж», «сложи зеркала»'),'список выученных команд уходит в подсказку');});

 t('очередь: Flash-Lite в режиме JSON, при её отказе Gemma с правилом в тексте',async()=>{
  const calls=net({gen:m=>/gemma/.test(m)?{status:503}:{text:'{"say":"Готово.","actions":[{"type":"volume","target":"set","value":30}]}'}});
  const w=await load(file),r=await call(w,req('/',ask('громкость 30')));
  assert.equal(r.body.m,'gemini-3-flash-lite');assert.deepEqual(r.body.actions,[{type:'volume',target:'set',value:30}]);
  assert.ok(!calls.some(c=>/gemma/.test(c.u)),'Flash-Lite ответила сразу, Gemma не тронута');
  const lite=calls.find(c=>c.u.includes('gemini-3-flash-lite:generateContent')).body;
  assert.equal(lite.generationConfig.responseMimeType,'application/json');assert.ok(lite.systemInstruction.parts[0].text.startsWith('Ты Той'));
  assert.deepEqual(lite.generationConfig.responseSchema.properties.actions.items.properties.type.enum.slice(0,2),['climate','seat_heat']);
  const calls2=net({gen:m=>/lite/.test(m)?{status:429}:{text:'{"say":"Готово.","actions":[{"type":"volume","target":"set","value":30}]}'}});
  const r2=await call(await load(file),req('/',ask('громкость 30')));
  assert.equal(r2.body.m,'gemma-4-26b-a4b-it','лимит Flash-Lite кончился — отвечает Gemma');assert.deepEqual(r2.body.actions,[{type:'volume',target:'set',value:30}]);
  const g=calls2.find(c=>c.u.includes('gemma-4-26b-a4b-it:generateContent')).body;
  assert.ok(!g.generationConfig.responseMimeType&&g.contents[0].parts[0].text.includes('Отвечай только одним объектом JSON'));});

 t('перегрузка Google (503): модель пробуется ещё раз, пока есть время',async()=>{
  let n=0;const calls=net({gen:m=>/lite/.test(m)&&++n===2?{text:'{"say":"Готово.","actions":[{"type":"volume","target":"down"}]}'}:{status:503}});
  const r=await call(await load(file),req('/',ask('сделай потише')));
  assert.equal(r.status,200);assert.equal(r.body.m,'gemini-3-flash-lite');assert.deepEqual(r.body.actions,[{type:'volume',target:'down'}]);
  const order=calls.filter(c=>c.u.includes(':generateContent')).map(c=>c.u.split('/models/')[1].split(':')[0]);
  assert.deepEqual(order,['gemini-3-flash-lite','gemma-4-26b-a4b-it','gemini-3-flash','gemini-3-flash-lite'],'сначала вся очередь, потом повтор');
  net({gen:()=>({status:503})});const calls3=net({gen:()=>({status:503})});
  const r3=await call(await load(file),req('/',ask('сделай потише')));
  assert.equal(r3.status,503);assert.equal(calls3.filter(c=>c.u.includes(':generateContent')).length,6,'каждая модель не больше двух раз');});

 t('ни одна модель не ответила: 503, при лимите: 429',async()=>{
  net({gen:()=>({status:503})});let w=await load(file),r=await call(w,req('/',ask('привет')));
  assert.equal(r.status,503);assert.equal(r.body.error,'model');assert.equal(r.body.say,'Нейросеть не ответила.');assert.deepEqual(r.body.actions,[]);
  net({gen:()=>({status:429})});w=await load(file);r=await call(w,req('/',ask('привет')));
  assert.equal(r.status,429);assert.equal(r.body.error,'quota');});

 const CFM='@cf/google/gemma-4-26b-a4b-it',WHISPER='@cf/openai/whisper-large-v3-turbo';
 t('резерв Cloudflare: Google отказал — отвечает Gemma на Cloudflare, первым резерв не становится',async()=>{
  const runs=[],AI={run:async(model,inp)=>{runs.push({model,inp});return {choices:[{message:{content:'{"say":"Готово.","actions":[{"type":"volume","target":"set","value":30}]}'}}]};}},env={...ENV,AI};
  const calls=net({gen:()=>({status:503})});const w=await load(file);
  assert.deepEqual((await call(w,new Request('https://toy.example/health'),env)).body.chat,['gemini-3-flash-lite',CFM,'gemma-4-26b-a4b-it','gemini-3-flash'],'резерв после Flash-Lite и до Gemma Google');
  const r=await call(w,req('/',ask('громкость 30')),env);
  assert.equal(r.status,200);assert.equal(r.body.m,CFM);assert.deepEqual(r.body.actions,[{type:'volume',target:'set',value:30}]);
  assert.deepEqual(calls.filter(c=>c.u.includes(':generateContent')).map(c=>c.u.split('/models/')[1].split(':')[0]),['gemini-3-flash-lite'],'резерв сразу после отказа Flash-Lite');
  const {model,inp}=runs[0];assert.equal(model,CFM);
  assert.deepEqual(inp.messages.map(m=>m.role),['user','assistant','user']);assert.ok(inp.messages[0].content.includes('Отвечай только одним объектом JSON'));
  assert.equal(inp.messages[2].content,'громкость 30');assert.deepEqual(inp.chat_template_kwargs,{enable_thinking:false},'без рассуждений: ответ нужен за секунды');
  assert.equal(inp.max_completion_tokens,400);assert.equal(inp.response_format,undefined,'режим JSON на Cloudflare замедлял ответ до 10 с');
  // Через 31 с пропуск Gemini истёк и Google снова отвечает: первой идёт Flash-Lite, а не резерв, ответивший последним.
  net({gen:()=>({text:'{"say":"Да.","actions":[]}'})});const now=Date.now;Date.now=()=>now()+31e3;
  try{const r2=await call(w,req('/',ask('привет')),env);assert.equal(r2.body.m,'gemini-3-flash-lite');assert.equal(runs.length,1);}finally{Date.now=now;}});

 t('резерв Cloudflare отвечает дольше срока одной модели (4,5 с) — его ждут до общего срока',async()=>{
  const env={...ENV,AI:{run:()=>new Promise(ok=>setTimeout(()=>ok({choices:[{message:{content:'{"say":"Готово.","actions":[{"type":"volume","target":"down"}]}'}}]}),5000))}};
  net({gen:()=>({status:503})});const t0=Date.now(),r=await call(await load(file),req('/',ask('сделай потише')),env);
  assert.equal(r.status,200);assert.equal(r.body.m,CFM);assert.deepEqual(r.body.actions,[{type:'volume',target:'down'}]);assert.ok(Date.now()-t0<9000);});

 t('резерв Cloudflare: суточные нейроны кончились — резерв пропускается час',async()=>{
  let n=0;const env={...ENV,AI:{run:async()=>{n++;throw new Error('4006: you have used up your daily free allocation of 10,000 neurons');}}};
  net({gen:()=>({status:503})});const w=await load(file);
  const r=await call(w,req('/',ask('привет')),env);assert.equal(r.status,503);assert.equal(r.body.error,'model');assert.equal(n,1,'429 резерва не повторяется');
  const s=(await call(w,req('/health',null,{method:'GET'}),env)).body.stat[CFM];
  assert.equal(s.status,429);assert.ok(s.until-s.at>=36e5-1e3,'как суточный лимит Gemini: час');
  await call(w,req('/',ask('привет')),env);assert.equal(n,1,'в пропуске резерв не вызывается');});

 t('резерв Cloudflare в поиске и в расшифровке речи (Whisper)',async()=>{
  const runs=[],env={...ENV,AI:{run:async(model,inp)=>{runs.push({model,inp});return {choices:[{message:{content:'Toyota выпустила обновление для bZ3X.'}}]};}}};
  net({bw:rssOf([{t:'Toyota bZ3X получила обновление прошивки',u:'https://auto.example/bz3x-ota',s:'Обновление по воздуху для bZ3X.'}]),gen:(m,b)=>b.tools?{status:429}:{status:503}});
  const r=await call(await load(file),req('/web',{q:'обновление Toyota bZ3X'}),env);
  assert.equal(r.body.src,'search');assert.equal(r.body.m,CFM);assert.equal(r.body.say,'Toyota выпустила обновление для bZ3X.');
  assert.equal(runs[0].inp.messages.length,1);assert.ok(runs[0].inp.messages[0].content.includes('Выдача поиска:'));assert.equal(runs[0].inp.max_completion_tokens,300);
  const ear=[],env2={...ENV,AI:{run:async(model,inp)=>{ear.push({model,inp});return {text:ear.length===1?' Той, включи печку на 24 ':'Продолжение следует...'};}}};
  const calls=net({gen:()=>({status:503})});const w=await load(file);
  const h=await call(w,req('/hear',{audio:'U'.repeat(5000)}),env2);
  assert.equal(h.body.text,'Той, включи печку на 24');assert.equal(h.body.m,WHISPER);
  assert.deepEqual(calls.filter(c=>c.u.includes(':generateContent')).map(c=>c.u.split('/models/')[1].split(':')[0]),['gemini-3-flash','gemini-3-flash-lite'],'Whisper после полной Flash и Flash-Lite');
  const i=ear[0].inp;assert.equal(i.audio,'U'.repeat(5000));assert.equal(i.language,'ru');assert.ok(i.initial_prompt.startsWith('Той, Тойота, климат')&&i.initial_prompt.endsWith('стоп'),i.initial_prompt);
  assert.equal((await call(w,req('/hear',{audio:'U'.repeat(5000)}),env2)).body.text,'','титры, которые Whisper пишет на тишине, — не речь');});

 t('ответ не в JSON и пустой ответ',async()=>{
  net({gen:()=>({text:'Сегодня **ясно**, смотрите https://example.com 🙂'})});let w=await load(file),r=await call(w,req('/',ask('как дела')));
  assert.equal(r.body.say,'Сегодня ясно, смотрите');assert.deepEqual(r.body.actions,[]);
  net({gen:()=>({text:'{"say":"","actions":[]}'})});w=await load(file);r=await call(w,req('/',ask('ммм')));
  assert.equal(r.body.say,'Не расслышал, повторите.');});

 t('длинный ответ обрезается до 30 слов по концу предложения',async()=>{
  const long='Первое предложение из десяти слов про погоду и дорогу сегодня. Второе предложение тоже из десяти слов о пробках в городе. Третье предложение лишнее и длинное, его водитель уже не услышит целиком никогда.';
  net({gen:()=>({text:JSON.stringify({say:long,actions:[]})})});const w=await load(file),r=await call(w,req('/',ask('расскажи')));
  assert.ok(words(r.body.say)<=30);assert.ok(r.body.say.endsWith('городе.'));
  net({gen:()=>({text:JSON.stringify({say:'слово '.repeat(45).trim(),actions:[]})})});const w2=await load(file),r2=await call(w2,req('/',ask('ещё')));
  assert.equal(words(r2.body.say),30);assert.ok(r2.body.say.endsWith('…'));});

 t('история разговора: последние 12 сообщений, первым всегда водитель',async()=>{const calls=net();const w=await load(file);
  const messages=[{role:'model',text:'Да, слушаю.'},...Array.from({length:14},(_,i)=>({role:i%2?'model':'user',text:'реплика '+i})),{role:'user',text:'а завтра?'}];
  const r=await call(w,req('/',{messages}));assert.equal(r.status,200);
  const body=calls.find(c=>c.u.includes(':generateContent')).body,c=body.contents.slice(2);
  assert.equal(c[0].role,'user');assert.equal(c[c.length-1].parts[0].text,'а завтра?');assert.ok(c.length<=12);
  const empty=await call(w,req('/',{messages:[{role:'model',text:'Слушаю.'}]}));assert.equal(empty.status,400);assert.equal(empty.body.error,'empty');});

 t('подсказка из переменной TOY_PROMPT заменяет встроенную',async()=>{const calls=net();const w=await load(file),own='Своя подсказка Toy. '.repeat(12);
  await call(w,req('/',ask('привет')),{...ENV,TOY_PROMPT:own});const s=sent(calls);
  assert.ok(s.includes('Своя подсказка Toy.'));assert.ok(!s.includes('Ты Той (Toy)'));
  const calls2=net();const w2=await load(file);await call(w2,req('/',ask('привет')),{...ENV,TOY_PROMPT:'коротко'});
  assert.ok(sent(calls2).includes('Ты Той (Toy)'),'слишком короткая переменная должна игнорироваться');});

 t('предел частоты считается по устройству, а не по IP',async()=>{net();const w=await load(file);let last;
  for(let i=0;i<61;i++)last=await call(w,req('/',ask('привет '+i),{device:'car-aaaa-0001'}));
  assert.equal(last.status,429);assert.equal(last.body.error,'rate');
  const other=await call(w,req('/',ask('привет'),{device:'car-bbbb-0002'}));assert.equal(other.status,200);});

 t('расшифровка речи: словарь машины, сначала полная Flash',async()=>{
  const calls=net({gen:()=>({text:'«Той, включи печку на 24»'})});const w=await load(file);
  const r=await call(w,req('/hear',{audio:'U'.repeat(5000)}));
  assert.equal(r.status,200);assert.equal(r.body.text,'Той, включи печку на 24');assert.equal(r.body.m,'gemini-3-flash');
  const body=calls.find(c=>c.u.includes(':generateContent')).body;
  assert.equal(body.contents[0].parts[0].inline_data.mime_type,'audio/wav');
  for(const word of ['Тойота','обдув лобового','2ГИС','шиномонтаж','стоп'])assert.ok(body.contents[0].parts[1].text.includes(word),word);
  assert.deepEqual((await call(w,req('/hear',{audio:'U'.repeat(100)}))).body,{v:1,text:''});
  net({gen:()=>({text:'-'})});const w2=await load(file);assert.equal((await call(w2,req('/hear',{audio:'U'.repeat(5000)}))).body.text,'');});

 t('поиск: курс ЦБ без нейросети',async()=>{
  const calls=net({cbr:{Date:'2026-12-06T11:30:00+03:00',Valute:{USD:{Value:78.1234},EUR:{Value:91.4},CNY:{Value:10.95}}}});const w=await load(file);
  const r=await call(w,req('/web',{q:'курс доллара',question:'какой курс доллара'}));
  assert.equal(r.body.src,'cbr');assert.equal(r.body.say,'Курс ЦБ на 06.12.2026: доллар — 78,12 рубля, евро — 91,40 рубля, юань — 10,95 рубля.');
  assert.ok(!calls.some(c=>c.u.includes(':generateContent')));
  const btc=net({cbr:{Date:'2026-12-06T11:30:00+03:00',Valute:{USD:{Value:78.1234}}},bn:rssOf([{t:'Курс биткоина опустился ниже 45 тысяч долларов',src:'РБК',d:'Fri, 04 Dec 2026 10:00:00 GMT'}]),gen:(m,b)=>b.tools?{status:429}:{text:'4 декабря биткоин опустился ниже 45 тысяч долларов, пишет РБК.'}});
  const w2=await load(file),r2=await call(w2,req('/web',{q:'курс биткоина',question:'сколько стоит биткоин'}));
  assert.equal(r2.body.src,'search','курс биткоина — не курс ЦБ');assert.ok(!btc.some(c=>c.u.includes('cbr-xml-daily')));});

 t('поиск: Google через Gemini отказал, ответ по новостям Bing и лентам с городом водителя',async()=>{
  const bn=rssOf([{t:'В Глазове открыли новый мост',src:'Глазовские вести',d:'Sat, 06 Dec 2026 09:00:00 GMT',s:'Мост через Чепцу открыли после ремонта.'},{t:'Курс биткоина упал ниже 45 тысяч',src:'РБК',d:'Sun, 07 Dec 2026 08:00:00 GMT'}]);
  const tass=rssOf([{t:'В Глазове выпал рекордный снег',u:'https://tass.ru/1',d:'Sun, 07 Dec 2026 07:00:00 GMT'},{t:'Сборная сыграла вничью',u:'https://tass.ru/2',d:'Sun, 07 Dec 2026 07:30:00 GMT'}]);
  const calls=net({bn,pages:{'https://tass.ru/rss/v2.xml':tass},gen:(m,b)=>b.tools?{status:429}:{text:'6 декабря в Глазове открыли новый мост, сообщают Глазовские вести.'}});const w=await load(file);
  const r=await call(w,req('/web',{q:'новости Глазов',question:'что нового в городе',context:{telemetry:{city:'Глазов'}}}));
  assert.equal(r.body.src,'search');assert.equal(r.body.say,'6 декабря в Глазове открыли новый мост, сообщают Глазовские вести.');
  assert.equal(r.body.n.news,2,'мост из Bing и снег из ТАСС, без биткоина и сборной');
  const prompt=calls.filter(c=>c.u.includes(':generateContent')&&!c.body.tools).map(c=>c.body.contents[0].parts[0].text).join('\n');
  assert.ok(prompt.includes('Водитель сейчас в городе Глазов.'));
  assert.ok(prompt.includes('7 декабря в 10:00: В Глазове выпал рекордный снег — ТАСС'),'время новости по Москве, лента названа изданием');
  assert.ok(prompt.includes('6 декабря в 12:00: В Глазове открыли новый мост — Глазовские вести: Мост через Чепцу открыли после ремонта.'));
  assert.ok(prompt.indexOf('рекордный снег')<prompt.indexOf('новый мост'),'свежие новости первыми');
  assert.ok(/Сейчас \d+ [а-я]+ 2\d{3} г\. в \d\d:\d\d по Москве\./.test(prompt),'модель знает текущие дату и время');
  assert.ok(prompt.includes('Вопрос о новостях: перескажи одну-две самые свежие новости'));
  assert.ok(!prompt.includes('биткоин')&&!prompt.includes('вничью'),'в ответ попало не по запросу');
  assert.ok(calls.some(c=>c.u.includes('bing.com/news/search')&&c.u.includes('qft=sortbydate%3d%221%22')),'новости Bing сортируются по дате');
  for(const feed of ['tass.ru/rss','ria.ru/export','lenta.ru/rss'])assert.ok(calls.some(c=>c.u.includes(feed)),'на вопрос о новостях читается лента '+feed);
  assert.ok(!calls.some(c=>c.u.includes('news.google.com')),'Google Новости из Cloudflare не отвечают');
  assert.deepEqual(calls.filter(c=>c.body?.tools).map(c=>c.u.split('/models/')[1]),['gemini-3-flash:generateContent']);
  await call(w,req('/web',{q:'новости Глазов'}));
  assert.equal(calls.filter(c=>c.body?.tools).length,1,'после 429 поиск Google не пробуется час');
  const lite=net({models:['gemini-flash-lite-latest','gemma-4-26b-a4b-it'],bn,gen:(m,b)=>b.tools?{status:429}:{text:'Открыли мост.'}});const w3=await load(file);
  await call(w3,req('/web',{q:'новости Глазов'}));
  assert.deepEqual(lite.filter(c=>c.body?.tools).map(c=>c.u.split('/models/')[1]),['gemini-flash-lite-latest:generateContent'],'без полной Flash поиск Google берёт Flash-Lite');
  net({gen:(m,b)=>b.tools?{status:429}:{text:'не должно понадобиться'}});const w2=await load(file);const none=await call(w2,req('/web',{q:'абвгд'}));assert.equal(none.body.say,'В интернете об этом сейчас ничего не нашёл.');
  const empty=await call(w2,req('/web',{q:'  '}));assert.equal(empty.body.say,'Не понял, что искать.');});

 t('поиск: на вопрос о новостях модель сказала «не нашёл» или не ответила, а новости есть — Той читает две последние',async()=>{
  const bn=rssOf([{t:'В Глазове открыли новый мост',src:'Глазовские вести',d:'Sat, 06 Dec 2026 09:00:00 GMT'},{t:'Курс биткоина упал ниже 45 тысяч',src:'РБК',d:'Sun, 07 Dec 2026 08:00:00 GMT'}]);
  const tass=rssOf([{t:'В Глазове выпал рекордный снег.',u:'https://tass.ru/1',d:'Sun, 07 Dec 2026 07:00:00 GMT'}]);
  const heads='Последние новости по теме. 7 декабря в 10:00: В Глазове выпал рекордный снег — ТАСС. 6 декабря в 12:00: В Глазове открыли новый мост — Глазовские вести.';
  net({bn,pages:{'https://tass.ru/rss/v2.xml':tass},gen:(m,b)=>b.tools?{status:429}:{text:'Свежих данных об этом не нашёл.'}});
  const r=await call(await load(file),req('/web',{q:'новости Глазов',question:'что нового в Глазове'}));
  assert.equal(r.body.src,'news');assert.equal(r.body.say,heads);
  net({bn,pages:{'https://tass.ru/rss/v2.xml':tass},gen:()=>({status:503})});
  const r2=await call(await load(file),req('/web',{q:'новости Глазов',question:'что нового в Глазове'}));
  assert.equal(r2.body.src,'news');assert.equal(r2.body.say,heads,'модель не ответила — новости всё равно прочитаны');
  net({bw:rssOf([{t:'Часы работы музея Глазова',u:'https://museum.example/',s:'Музей Глазова работает со вторника.'}]),gen:(m,b)=>b.tools?{status:429}:{text:'Свежих данных об этом не нашёл.'}});
  const r3=await call(await load(file),req('/web',{q:'музей Глазов часы работы',question:'до скольки работает музей'}));
  assert.equal(r3.body.src,'search');assert.equal(r3.body.say,'Свежих данных об этом не нашёл.','не о новостях — ответ модели не подменяется');});

 t('поиск: выдача Bing и DuckDuckGo lite только по словам запроса, две страницы читаются',async()=>{
  const bw=rssOf([{t:'Установка обновлений Windows',u:'https://support.microsoft.com/windows-update',s:'Как получить последние обновления Windows.'},{t:'Toyota bZ3X получила обновление прошивки',u:'https://auto.example/bz3x-ota?utm=1',s:'Обновление по воздуху для bZ3X.'}]);
  const dl=liteOf([{u:'//duckduckgo.com/l/?uddg='+encodeURIComponent('https://forum.example/bz3x')+'&rut=1',t:'Форум Toyota bZ3X: обновление',s:'Владельцы bZ3X обсуждают обновление магнитолы.'},{u:'https://other.example/x',t:'Рецепт борща',s:'Свёкла, капуста.'}]);
  const article='<html><body><nav>меню</nav><article>'+'Toyota выпустила обновление для bZ3X с новой навигацией. '.repeat(8)+'</article></body></html>';
  const calls=net({bw,dl,pages:{'https://auto.example/bz3x-ota':article,'https://forum.example/bz3x':article},gen:(m,b)=>b.tools?{status:429}:{text:'Toyota выпустила обновление для bZ3X с новой навигацией, пишет auto.example.'}});
  const w=await load(file),r=await call(w,req('/web',{q:'обновление Toyota bZ3X'}));
  assert.equal(r.body.src,'search');assert.deepEqual(r.body.n,{news:0,links:2,pages:2,wiki:0});
  const prompt=calls.filter(c=>c.u.includes(':generateContent')&&!c.body.tools).map(c=>c.body.contents[0].parts[0].text).join('\n');
  assert.ok(prompt.includes('1. Toyota bZ3X получила обновление прошивки — Обновление по воздуху для bZ3X. [auto.example]'));
  assert.ok(prompt.includes('2. Форум Toyota bZ3X: обновление — Владельцы bZ3X обсуждают обновление магнитолы. [forum.example]'));
  assert.ok(prompt.includes('Текст страницы auto.example, загружен только что: Toyota выпустила обновление'));
  assert.ok(prompt.indexOf('Текст страницы')<prompt.indexOf('Выдача поиска'),'не о новостях: первыми тексты страниц, они свежее');
  assert.ok(!prompt.includes('Вопрос о новостях'));
  assert.ok(!prompt.includes('Windows')&&!prompt.includes('борщ'),'мусор выдачи попал в ответ');
  assert.ok(!calls.some(c=>/tass\.ru|ria\.ru|lenta\.ru/.test(c.u)),'ленты новостей нужны только на вопросы о новостях');
  assert.ok(calls.some(c=>c.u.startsWith('https://auto.example/bz3x-ota')),'первая страница выдачи прочитана');});

 t('метод, путь и тело запроса',async()=>{net();const w=await load(file);
  assert.equal((await call(w,req('/',null,{method:'GET'}))).status,405);
  assert.equal((await call(w,req('/other',ask('x')))).status,404);
  for(const raw of ['oops','null','[1,2]','"текст"'])assert.equal((await call(w,req('/',null,{raw}))).body.error,'bad-json',raw);
  const noKey=await call(w,req('/',ask('x')),{TOY_TOKEN:TOKEN});assert.equal(noKey.status,503);assert.equal(noKey.body.error,'no-key');});
}
