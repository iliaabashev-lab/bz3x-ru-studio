// Тесты /v2 без сети: Google, Open-Meteo, ЦБ и поиск отвечают заготовками.
import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {build} from '../words.mjs';

const TOKEN='test-token-0123456789abcdef',ENV={GEMINI_API_KEY:'k',TOY_TOKEN:TOKEN};
const NO='Извините, точных данных сейчас не нашёл',CANT='Извините, такого я не умею';
let serial=0;
const load=async()=>(await import('../index.js?v2='+(++serial))).default;
const WAVB='UklGR'+'A'.repeat(9003),voiced=(data=WAVB,mime='audio/wav')=>({steps:[{type:'model_output',content:[{type:'audio',mime_type:mime,data}]}]}),PCM=Buffer.alloc(4800).toString('base64');
const LITE='gemini-3.8-flash-lite-tts',FLASH='gemini-3.8-flash-tts',P31='gemini-3.1-flash-tts-preview',P25='gemini-2.5-flash-preview-tts';
const daily={error:{details:[{violations:[{quotaId:'GenerateRequestsPerDayPerProjectPerModel-FreeTier'}]}]}},minute={error:{details:[{violations:[{quotaId:'GenerateRequestsPerMinutePerProjectPerModel-FreeTier'}]},{retryDelay:'37s'}]}};
const meteo={current:{temperature_2m:-5.2,weather_code:73,wind_speed_10m:3.1},daily:{weather_code:[73,0,61],temperature_2m_max:[-3,1,2],temperature_2m_min:[-9,-4,-1],precipitation_probability_max:[70,5,80],wind_speed_10m_max:[4,2,5]}};
function net(o={}){const calls=[];
 globalThis.fetch=async(input,init={})=>{const u=String(input),body=typeof init.body==='string'&&init.body[0]==='{'?JSON.parse(init.body):init.body;calls.push({u,body,h:init.headers});
  assert.ok(init.signal instanceof AbortSignal,'запрос без предела времени: '+u);
  // Речь: o.say(модель, тело, адрес) отвечает {status, d}; без него нормы нет.
  if(u.includes('/interactions')||body?.generationConfig?.responseModalities){const m=body.model||u.split('/models/')[1].split(':')[0],r=o.say?o.say(m,body,u):{status:429};return Response.json(r.d||{},{status:r.status||200});}
  if(u.includes('/v1beta/models?'))return Response.json({models:(o.models||['gemini-3.5-flash-lite','gemini-3.8-flash']).map(m=>({name:'models/'+m,supportedGenerationMethods:['generateContent']}))});
  if(u.includes(':generateContent')){const m=u.split('/models/')[1].split(':')[0],r=o.gen?o.gen(m,body):{text:'{"reply":"Да","actions":[]}'};
   if(r.status)return Response.json({error:{}},{status:r.status});
   return Response.json({candidates:[{content:{parts:[{text:r.text}]},groundingMetadata:r.grounded?{groundingChunks:[{}]}:undefined}]});}
  if(u.includes('geocoding-api'))return Response.json(o.geo||{results:[{latitude:55.75,longitude:37.62,name:'Москва',population:10381222}]});
  if(u.includes('api.open-meteo.com'))return o.meteo===null?new Response('',{status:500}):Response.json(o.meteo||meteo);
  if(u.includes('api.coinbase.com'))return o.coin?Response.json({data:{amount:o.coin}}):new Response('',{status:500});
  if(u.includes('cbr-xml-daily'))return o.cbr===null?new Response('',{status:500}):Response.json(o.cbr||{Date:'2027-01-01T11:30:00+03:00',Valute:{USD:{Value:92.5,Nominal:1},EUR:{Value:100.123,Nominal:1},CNY:{Value:12.7,Nominal:1}}});
  if(u.includes('wikipedia.org'))return Response.json(o.wiki?o.wiki(decodeURIComponent(u.split('gsrsearch=')[1])):{});
  if(/tass\.ru|ria\.ru|lenta\.ru/.test(u))return new Response(o.feed?o.feed(u):'');
  if(u.includes('bing.com/search'))return new Response(o.bw||'');
  if(u.includes('bing.com/news'))return new Response(o.bn||'');
  if(u.includes('lite.duckduckgo'))return new Response(o.dl||'');
  if(u.includes('site.example'))return new Response(o.page||'');
  return new Response('',{status:404});};
 return calls;}
const rss=(...t)=>'<rss>'+t.map(x=>'<item><title>'+x+'</title><link>https://site.example/'+encodeURIComponent(x)+'</link><description>'+x+'</description><pubDate>Fri, 01 Jan 2027 10:00:00 GMT</pubDate></item>').join('')+'</rss>';
const req=(path,body,{token=TOKEN,method='POST',device='dev-0001-abcd'}={})=>new Request('https://toy.example'+path,{method,headers:{'Content-Type':'application/json','CF-Connecting-IP':'10.0.0.1','X-Toy-Client':'toy-android/2.0.0',Authorization:'Bearer '+token,'X-Device-Id':device},body:method==='POST'?JSON.stringify(body):undefined});
const base={lat:58.14,lon:52.66,city:'Глазов',default_city:'Глазов',tz_offset_min:240,local_iso_time:'2027-01-02T14:05:00+04:00',speed:0,range_km:412,soc:78,interior_temp:null,tts:false};
const say=async(text,o={},extra={},env=ENV)=>{const calls=net(o),w=await load(),r=await w.fetch(req('/v2/turn',{...base,local_transcript:text,...extra}),env);return {status:r.status,b:await r.json(),calls,w};};
const spoke=c=>c.filter(x=>x.u.includes('/interactions')||x.body?.generationConfig?.responseModalities),asked=c=>c.filter(x=>x.u.includes(':generateContent')&&!x.body?.generationConfig?.responseModalities);

test('доступ: токен, метод, маршрут, тело',async()=>{net();const w=await load();
 assert.equal((await w.fetch(req('/v2/turn',{},{token:'bad'}),ENV)).status,401);
 assert.equal((await w.fetch(req('/v2/turn',null,{method:'GET'}),ENV)).status,405);
 assert.equal((await w.fetch(req('/v2/nope',{}),ENV)).status,404);
 assert.equal((await w.fetch(req('/v2/turn',[]),ENV)).status,400);
 const h=await (await w.fetch(new Request('https://toy.example/v2/health'),{...ENV,AI:{}})).json();
 assert.deepEqual(h,{ok:true,v:2,key:true,toy:true,ai:true,voice:'gemini/Algenib'});});

test('погода: точные цифры Open-Meteo, модель не зовётся',async()=>{
 const a=await say('Какая сейчас погода?');
 assert.equal(a.b.reply,'Сейчас минус 5 градусов, снег. За день от минус 9 до минус 3 градусов, вероятность осадков 70 процентов');
 assert.equal(a.b.src,'open-meteo');assert.equal(asked(a.calls).length,0);
 assert.equal((await say('погода завтра')).b.reply,'Завтра ясно, от минус 4 до 1 градуса','слабый ветер и сухой день не удлиняют ответ');
 assert.match((await say('какой завтра ветер')).b.reply,/ветер 2 метра в секунду/,'спросили о ветре: он назван');
 assert.match((await say('нужен ли зонт')).b.reply,/^Зонт лучше взять\. Сейчас/);assert.match((await say('нужен ли завтра зонт')).b.reply,/^Зонт вряд ли понадобится\. Завтра ясно/);
 assert.equal((await say('будет ли дождь послезавтра')).b.reply,'Послезавтра дождь, от минус 1 до 2 градусов, ветер 5 метров в секунду. Вероятность осадков 80 процентов');
 assert.equal((await say('какая погода',{meteo:null})).b.reply,NO,'служба молчит: честный отказ');
 const noGps=await say('какая погода',{geo:{results:[{latitude:58.1,longitude:52.6,name:'Глазов'}]}},{lat:null,lon:null});
 assert.match(noGps.b.reply,/^Глазов: сейчас минус 5/,'без координат место названо вслух');});

test('погода в другом городе: действие модели выполняет воркер',async()=>{
 const a=await say('Какая завтра погода в Москве?',{gen:()=>({text:'{"transcript":"Какая завтра погода в Москве?","reply":"","actions":[{"name":"get_weather","city":"Москва","day":"tomorrow"}]}'})});
 assert.match(a.b.reply,/^В городе Москва завтра ясно/);assert.deepEqual(a.b.actions,[]);
 const lie=await say('Какая завтра погода в Москве?',{gen:()=>({text:'{"reply":"Завтра в Москве плюс 20","actions":[]}'})});
 assert.equal(lie.b.reply,NO,'выдуманная моделью погода не звучит, местная вместо чужой не подставляется');});

test('курс валют: ЦБ напрямую',async()=>{const a=await say('какой курс доллара');
 assert.equal(a.b.reply,'Курс Центробанка на 1 января: доллар 92 рубля 50 копеек');assert.equal(asked(a.calls).length,0);
 assert.match((await say('курс евро и юаня')).b.reply,/евро 100 рублей 12 копеек, юань 12 рублей 70 копеек/);
 assert.equal((await say('какой курс доллара',{cbr:null,gen:()=>({text:'Доллар стоит 30 рублей'})})).b.reply,NO,'ЦБ молчит, поиск пуст: память модели не звучит');});

test('свежий вопрос: ответ только из найденного',async()=>{
 const bw=rss('Зенит выиграл у Спартака 2:1 в матче чемпионата');let prompt='';
 const a=await say('кто выиграл вчера матч Зенит Спартак',{bw,gen:(m,b)=>{prompt=JSON.stringify(b);return {text:'Зенит победил Спартак со счётом 2:1. [1]'};}});
 assert.equal(a.b.reply,'Зенит победил Спартак со счётом 2:1.');assert.equal(a.b.src,'web');assert.ok(prompt.includes('Зенит выиграл у Спартака'));
 const empty=await say('кто выиграл вчера матч Зенит Спартак',{gen:()=>({text:'{"reply":"Выиграл Зенит 5:0","actions":[]}'})});
 assert.equal(empty.b.reply,NO);
 const none=await say('кто выиграл вчера матч Зенит Спартак',{bw,gen:()=>({text:NO+'.'})});assert.equal(none.b.reply,NO);});

test('поиск Google: включается только переменной, без responseMimeType; 429 запоминается и не повторяется',async()=>{
 const G='gemini-3.8-flash',E={...ENV,GEMINI_SEARCH_MODEL:G},models=['gemini-3.5-flash-lite',G];let b1=null;
 const off=await say('назови столицу России',{models});assert.ok(asked(off.calls).every(x=>!x.body.tools),'бесплатному ключу поиск Google закрыт');
 assert.ok(asked(off.calls)[0].u.includes('/gemini-3.5-flash-lite:'),'первой идёт модель, открытая новым ключам');
 const a=await say('кто сейчас президент Франции',{models,gen:(m,b)=>{b1=b1||{m,b};return {text:'Вот ответ:\n```json\n{"transcript":"кто сейчас президент Франции","reply":"По данным на январь 2027 года, имя из поиска.","actions":[],}\n```',grounded:true};}},{},E);
 assert.equal(b1.m,G);assert.ok(b1.b.tools[0].google_search);assert.equal(b1.b.generationConfig.responseMimeType,undefined);
 assert.equal(a.b.src,'google');assert.equal(a.b.reply,'По данным на январь 2027 года, имя из поиска.');
 const gen=(m,b)=>b.tools?{status:429}:{text:'{"reply":"Москва, столица России","actions":[]}'};
 const c=await say('назови столицу России',{models,gen},{},E);assert.equal(c.b.reply,'Москва, столица России');
 const calls=net({models,gen});await c.w.fetch(req('/v2/turn',{...base,local_transcript:'назови столицу Италии'}),E);
 const again=asked(calls).filter(x=>x.body.tools);assert.equal(again.length,0);});

test('в найденном нет ответа: один точный поиск по запросу модели, потом честный отказ',async()=>{
 const q='кто победил на последних выборах президента сша',bn=rss('Выборы президента в Сербии'),about='Президентские выборы в США 2024',seen=[];
 const wiki=x=>{seen.push(x);return x===about?{query:{pages:{2:{index:2,title:'Вторая',extract:'вторая статья'},1:{index:1,title:about,extract:'Победу одержал Дональд Трамп, 5 ноября 2024 года.'}}}}:{};};
 const gen=(m,b)=>{const t=b.contents.at(-1).parts[0].text;return {text:t.includes('Победу одержал')?'Дональд Трамп, выборы прошли 5 ноября 2024 года.':t.includes('«ПОИСК: »')?'ПОИСК: '+about:NO+'.'};};
 const a=await say(q,{bn,wiki,gen});assert.equal(a.b.reply,'Дональд Трамп, выборы прошли 5 ноября 2024 года.');assert.equal(a.b.src,'web');assert.deepEqual(seen,[q,about]);assert.equal(asked(a.calls).length,2);
 const last=JSON.stringify(asked(a.calls)[1].body);assert.ok(last.indexOf('Победу одержал')<last.indexOf('вторая статья'),'статьи идут по порядку поиска');
 const b=await say(q,{bn,gen:()=>({text:'ПОИСК: '+about})});assert.equal(b.b.reply,NO,'просьба о поиске вслух не звучит');assert.ok(asked(b.calls).length<=2);});

test('день месяца словом: звучит порядковым числом',async()=>{
 const a=await say('какие сегодня главные новости',{bn:rss('Заметка'),gen:()=>({text:'Два января прошёл парад, а тридцать один декабря был салют. Двадцать два января будет матч, ему два года.'})},{tts:true});
 assert.equal(a.b.reply,'2 января прошёл парад, а 31 декабря был салют. 22 января будет матч, ему два года.');
 assert.match(JSON.stringify(spoke(a.calls)[0].body),/Второго января прошёл парад, а тридцать первого декабря был салют. Двадцать второго января/i);});

test('новости: несколько источников, «данных нет» внутри новости не отказ',async()=>{
 const item=(n,i)=>'<item><title>'+n+' заметка '+i+'</title><link>https://'+n+'/'+i+'</link><description>текст</description><pubDate>Fri, 01 Jan 2027 1'+i+':00:00 GMT</pubDate></item>',feed=u=>{const n=/tass\.ru|ria\.ru|lenta\.ru/.exec(u)[0];return '<rss>'+[0,1,2,3,4].map(i=>item(n,i)).join('')+'</rss>';};
 let prompt='';const text='В Дубае произошли взрывы, данных о пострадавших нет. В Москве открыли станцию метро.';
 const a=await say('какие сегодня главные новости',{feed,gen:(m,b)=>{prompt=b.contents.at(-1).parts[0].text;return {text};}});
 assert.equal(a.b.reply,text);assert.match(prompt,/две или три разные/);
 for(const n of ['tass.ru','ria.ru','lenta.ru'])assert.equal(prompt.split(n+' заметка').length-1,3,n);
 assert.ok(a.b.ms>=0);});

test('цена биткоина: живая цифра без модели, источник молчит: обычный поиск',async()=>{
 const a=await say('сколько сейчас стоит биткоин',{coin:'46965.51'});assert.equal(a.b.reply,'Биткоин сейчас стоит примерно 47000 долларов');assert.equal(a.b.src,'coinbase');assert.equal(asked(a.calls).length,0);
 assert.equal((await say('курс эфириума',{coin:'1541.41'})).b.reply,'Эфириум сейчас стоит примерно 1541 доллар');
 const b=await say('сколько сейчас стоит биткоин',{gen:()=>({text:NO+'.'})});assert.equal(b.b.reply,NO);
 const c=await say('сколько стоил биткоин год назад',{coin:'46965.51',gen:()=>({text:NO+'.'})});assert.notEqual(c.b.src,'coinbase');});

// 2 января 2027 года суббота. Неделя вперёд: снег во вторник и в четверг.
const week={current:{temperature_2m:-18,weather_code:0,wind_speed_10m:2},daily:{weather_code:[0,3,0,73,1,75,2],temperature_2m_max:[-18,-15,-10,-4,-6,-3,-8],temperature_2m_min:[-23,-21,-17,-9,-12,-7,-14],precipitation_probability_max:[0,5,0,80,10,70,5],wind_speed_10m_max:[2,2,3,3,2,2,2]}};
test('погода по дням: выходные, день недели, число, неделя; дальше недели честный отказ',async()=>{
 const ask=async(q,o={})=>{const a=await say(q,{meteo:week,...o});return [a.b.reply,asked(a.calls).length];};
 assert.deepEqual(await ask('какая погода на выходных'),['Сегодня ясно, от минус 23 до минус 18 градусов. Завтра пасмурно, от минус 21 до минус 15 градусов',0]);
 assert.deepEqual(await ask('Какая погода во вторник?'),['Во вторник снег, от минус 9 до минус 4 градусов. Вероятность осадков 80 процентов',0]);
 const ice={...week,daily:{...week.daily,weather_code:[0,66,0,73,1,75,2]}};assert.match((await ask('погода завтра',{meteo:ice}))[0],/^Завтра дождь и гололёд/);
 assert.deepEqual(await ask('погода на неделю'),['За неделю от минус 23 до минус 3 градусов. Осадки возможны во вторник и в четверг',0]);
 const gen=()=>({text:'{"reply":"","actions":[{"name":"get_weather","city":"","day":"today"}]}'}),none=(m,b)=>/населённый пункт, о погоде/.test(b.systemInstruction?.parts[0].text)?{text:'нет'}:gen();
 for(const [q,r] of [['какая погода 7 января',/^В четверг снег/],['какая погода пятого января',/^Во вторник снег/],['какая погода будет через три дня',/^Во вторник снег/],['какая погода 20 января',/только на неделю вперёд/],['какая погода в феврале',/только на неделю вперёд/],['какая погода на следующей неделе',/только на неделю вперёд/],['какая погода была вчера',/не нашёл/]])assert.match((await ask(q,{gen:none}))[0],r,q);});

test('погода: город, потерянный моделью, узнаётся отдельно, местная погода вместо чужой не звучит',async()=>{
 for(const first of ['{"reply":"","actions":[{"name":"get_weather","city":"","day":"tomorrow"}]}','{"reply":"Завтра в Перми ясно","actions":[]}']){
  const gen=t=>(m,b)=>/населённый пункт, о погоде/.test(b.systemInstruction?.parts[0].text)?t:{text:first},o=t=>({gen:gen(t),meteo:week,geo:{results:[{latitude:58,longitude:56.2,name:'Пермь',population:982419}]}});
  const a=await say('погода в Перми завтра',o({text:'Пермь'}));assert.equal(a.b.reply,'В городе Пермь завтра пасмурно, от минус 21 до минус 15 градусов');
  assert.match(a.calls.find(c=>c.u.includes('geocoding')).u,/name=%D0%9F%D0%B5%D1%80%D0%BC%D1%8C$/);
  assert.equal((await say('погода в Перми завтра',o({status:500}))).b.reply,NO,'города узнать не удалось');
  if(first.includes('reply":"Завтра'))assert.match((await say('холодно ли сейчас в Перми',o({text:'Пермь'}))).b.reply,/^В городе Пермь сейчас минус 18/);
  assert.match((await say('расскажи пожалуйста какая завтра погода',o({text:'нет'}))).b.reply,/^Завтра пасмурно/,'города в вопросе нет: погода за окном');}});

test('анекдот и «почему» не ищутся в интернете, недавнее событие ищется',async()=>{
 const gen=own=>(m,b)=>({text:/Поиск здесь не нужен/.test(b.contents.at(-1).parts[0].text)?own:'{"reply":"","actions":[{"name":"web_search","text":"запрос"}]}'});
 const a=await say('Расскажи короткий анекдот.',{gen:gen('{"reply":"Едет Штирлиц.","actions":[]}')});assert.equal(a.b.reply,'Едет Штирлиц.');assert.equal(a.b.src,'model');assert.ok(!a.calls.some(c=>/bing|duckduckgo/.test(c.u)));
 const sky=await say('Почему небо голубое?',{gen:()=>({text:'{"reply":"Воздух рассеивает синий свет.","actions":[]}'})});assert.equal(sky.b.src,'model','«почему» это не «почём»');
 const b=await say('Почему закрыли мост',{gen:gen('{"reply":"","actions":[{"name":"web_search","text":"мост"}]}')});assert.ok(b.calls.some(c=>/bing|duckduckgo/.test(c.u)));});

test('погода в своём городе, названном вслух: модель не нужна; чужой город уходит модели',async()=>{
 for(const q of ['какая сейчас погода в Глазове','Какая завтра погода в городе Глазов?']){const a=await say(q);assert.equal(asked(a.calls).length,0,q);assert.equal(a.b.src,'open-meteo');}
 const b=await say('какая погода в Москве',{gen:()=>({text:'{"reply":"","actions":[{"name":"get_weather","city":"Москва","day":"today"}]}'})});assert.equal(asked(b.calls).length,1);assert.match(b.b.reply,/Москв/);});

test('разбор жалобы: источники видны только с ключом приложения',async()=>{
 const get=async token=>{net({bn:rss('Заметка')});const w=await load();return (await w.fetch(new Request('https://toy.example/v2/health?probe=1&q=заметка',{headers:token?{Authorization:'Bearer '+token,'X-Device-Id':'dev-0001-abcd','X-Toy-Client':'toy-android/2.0.0'}:{}}),ENV)).json();};
 const a=await get(TOKEN);assert.equal(a.sources.bing_news.items,1);assert.match(a.steps[0].text,/Заметка/);assert.ok(a.google['gemini-3.5-flash-lite']);
 const b=await get('');assert.equal(b.sources,undefined);assert.equal(b.ok,true);});

test('звук уходит в модель одним запросом, без Whisper',async()=>{let parts=null;
 const a=await say('',{gen:(m,b)=>{parts=parts||b.contents.at(-1).parts;return {text:'{"transcript":"закрой окна и включи подогрев","reply":"Закрываю окна и включаю подогрев","actions":[{"name":"window","value":0,"zone":"all"},{"name":"seat_heat","value":2}]}'};}},{audio_b64:WAVB});
 assert.deepEqual(parts[1].inline_data,{mime_type:'audio/wav',data:WAVB});
 assert.deepEqual(a.b.actions,[{name:'window',value:0,zone:'all'},{name:'seat_heat',value:2}]);assert.equal(a.b.transcript,'закрой окна и включи подогрев');
 assert.equal(a.b.reply,'','о командах говорит сама машина');assert.equal(a.b.extra,false);
 const e=await say('',{},{audio_b64:null});assert.equal(e.b.reply,'');assert.equal(asked(e.calls).length,0,'пустой запрос модель не тратит');});

test('действия проверяются строго',async()=>{const act=async list=>(await say('сделай что-нибудь этакое',{gen:()=>({text:JSON.stringify({reply:'Делаю',actions:list})})})).b;
 const r=await act([{name:'climate_temp',value:45}]);assert.deepEqual(r.actions,[]);assert.equal(r.reply,'Могу поставить от 18 до 32 градусов');
 assert.equal((await act([{name:'reboot'}])).reply,CANT);
 assert.deepEqual((await act([{name:'constructor'},{name:'seat_heat',value:4},{name:'window',value:50,zone:'roof'},{name:'climate_ac'},{name:'climate_ac',on:'yes'},{name:'trunk',text:'explode'},{name:'climate_temp',value:'22',zone:'driver'}])).actions,[],'берутся первые шесть, все неверны');
 assert.deepEqual((await act([{name:'climate_temp',value:'22',zone:'driver'}])).actions,[{name:'climate_temp',value:22,zone:'driver'}]);
 assert.equal((await act(Array(6).fill({name:'volume_step',value:5}))).actions.length,4);});

test('разбор ответа модели и текст для голоса',async()=>{
 const g=async text=>(await say('расскажи про жирафа',{gen:()=>({text})})).b;
 assert.equal((await g('{"reply":"Жираф ест { листья }","actions":[]} пояснение {')).reply,'Жираф ест { листья }');
 assert.equal((await g('{"reply":"Оборванный ответ","actions":[{"name":"trunk","te')).reply,'Оборванный ответ');
 assert.deepEqual((await g('{"reply":"Оборванный ответ","actions":[{"name":"trunk","te')).actions,[]);
 assert.equal((await g('Просто текст **жирный** https://a.ru/x')).reply,'Просто текст жирный');
 const long=await g(JSON.stringify({reply:'Первое предложение о жирафах. Второе предложение. Третье лишнее. '+'я'.repeat(400)}));
 assert.equal(long.reply,'Первое предложение о жирафах. Второе предложение.');
 assert.ok((await g(JSON.stringify({reply:'слово '.repeat(100)}))).reply.length<=220);});

test('Gemini недоступна: Workers AI слушает Whisper и отвечает Llama; нет и его: честная ошибка',async()=>{const used=[];
 const AI={run:async(m,i)=>{used.push(m);return m.includes('whisper')?{text:'включи подогрев руля'}:{response:'{"reply":"Грею руль","actions":[{"name":"wheel_heat","on":true}]}'};}};
 const a=await say('',{gen:()=>({status:429})},{audio_b64:WAVB},{...ENV,AI});
 assert.deepEqual(used,['@cf/openai/whisper-large-v3-turbo','@cf/meta/llama-3.3-70b-instruct-fp8-fast']);assert.deepEqual(a.b.actions,[{name:'wheel_heat',on:true}]);
 const n=await say('расскажи про жирафа',{gen:()=>({status:503})});assert.equal(n.status,503);assert.equal(n.b.error,'brain');
 const noKey=await say('расскажи про жирафа',{},{},{TOY_TOKEN:TOKEN,AI});assert.equal(noKey.status,200,'без ключа Gemini работает Workers AI');});

test('команда и вопрос вместе: звучит только ответ на вопрос',async()=>{
 const ask=async(text,reply,actions)=>(await say(text,{gen:()=>({text:JSON.stringify({reply,actions})})},{tts:true})).b,heat={name:'seat_heat',value:2};
 const a=await ask('включи подогрев и скажи столицу Франции','Хорошо, включаю подогрев. Столица Франции Париж.',[heat]);assert.equal(a.reply,'Столица Франции Париж.');assert.equal(a.extra,true);assert.deepEqual(a.actions,[heat]);
 const b=await ask('мне холодно, сделай что-нибудь','Конечно, сделал теплее!',[heat]);assert.equal(b.reply,'');assert.equal(b.extra,false);assert.equal(b.voice_wait,0,'голос для команды не просится');
 const c=await ask('включи подогрев и поставь климат на сорок','Хорошо',[heat,{name:'climate_temp',value:40}]);assert.equal(c.reply,'Могу поставить от 18 до 32 градусов');assert.equal(c.extra,true);assert.equal(c.fixed,true,'невыполненная часть не замалчивается');
 const w=await ask('включи подогрев и скажи погоду в Москве','',[heat,{name:'get_weather',city:'Москва',day:'today'}]);assert.match(w.reply,/^В городе Москва сейчас/);assert.equal(w.extra,true);});

test('характер: один на разговор и на пересказ найденного, в фразах нет сухости и «е» вместо «ё»',async()=>{let sys='',dig='';
 await say('расскажи про жирафа',{gen:(m,b)=>{sys=b.systemInstruction.parts[0].text;return {text:'{"reply":"Да","actions":[]}'};}});
 await say('кто выиграл вчера матч Зенит Спартак',{bw:rss('Зенит выиграл у Спартака 2:1 в матче чемпионата'),gen:(m,b)=>{dig=b.contents[0].parts[0].text;return {text:'Зенит выиграл 2:1'};}});
 const manner=sys.split('\n').slice(0,3).join('\n');assert.match(manner,/вежливый и тёплый/);assert.match(manner,/на «вы»/);assert.ok(dig.startsWith(manner),'тот же характер у поиска');
 const src=readFileSync(new URL('../index.js',import.meta.url),'utf8'),v2=src.slice(src.indexOf('Той v2 ═'));assert.doesNotMatch(v2,/azure|dmitry|Charon/i);});

test('речь: Algenib, подача отдельным полем и никогда в тексте',async()=>{
 const g=await say('какая погода',{say:()=>({d:voiced()})},{tts:true}),one=spoke(g.calls);assert.equal(one.length,1);
 assert.equal(g.b.audio_b64,WAVB);assert.equal(g.b.voice,'gemini/Algenib');assert.equal(g.b.cache,true);assert.equal(g.b.voice_wait,0);
 const b=one[0].body,part=b.input[0].content[0];assert.equal(b.model,LITE);assert.deepEqual(b.generation_config,{speech_config:[{voice:'Algenib',language:'ru-RU'}]});assert.deepEqual(b.response_format,{type:'audio'});
 assert.equal(part.text,'Сейчас минус пять градусов, снег. За день от минус девяти до минус трёх градусов, вероятность осадков семьдесят процентов.');
 assert.equal(part.annotations[0].type,'speech_metadata');assert.match(part.annotations[0].style,/^Warm/);
 // Ни в одном запросе к любой модели текст не содержит ни слова подачи.
 const all=[];net({say:(m,b,u)=>{all.push({m,b,u});return {status:400};}});const r=await (await load()).fetch(req('/v2/tts',{text:'Окно открыто'}),ENV);assert.equal(r.status,503);
 assert.deepEqual(all.map(x=>x.m),[LITE,LITE,LITE,FLASH,FLASH,FLASH,P31,P31,P25,P25]);
 for(const {m,b} of all){const t=b.input?b.input[0].content[0].text:b.contents[0].parts[0].text;assert.equal(t,'Окно открыто.');if(!b.input)assert.deepEqual(Object.keys(b.contents[0].parts[0]),['text']);if(![LITE,FLASH].includes(m))assert.doesNotMatch(JSON.stringify(b),/Warm|style/);}});

test('речь: рабочий способ запоминается, подача отвергнута без потери голоса',async()=>{
 const seen=[];net({say:(m,b,u)=>{seen.push(u.includes('interactions')?'i':'g');return u.includes('interactions')?{status:400}:{d:{candidates:[{content:{parts:[{inlineData:{mimeType:'audio/L16;codec=pcm;rate=24000',data:PCM}}]}}]}};}});
 const w=await load();for(const text of ['Сейчас -7°','Окно открыто']){const r=await w.fetch(req('/v2/tts',{text}),ENV);assert.equal(r.status,200);assert.equal((await r.arrayBuffer()).byteLength,4844);}
 assert.deepEqual(seen,['i','g','g']);});

test('норма голоса: модели по очереди, срок отдыха честный',async()=>{
 const only=ok=>m=>m===ok?{d:voiced()}:{status:429,d:minute};
 for(const [ok,keep] of [[FLASH,'1'],[P31,'0'],[P25,'0']]){net({say:only(ok)});const r=await (await load()).fetch(req('/v2/tts',{text:'Окно открыто'}),ENV);assert.equal(r.status,200,ok);assert.equal(r.headers.get('X-Toy-Way').split('/')[0],ok);assert.equal(r.headers.get('X-Toy-Voice'),'gemini/Algenib');assert.equal(r.headers.get('X-Toy-Keep'),keep,'вечно хранится только голос основных моделей');}
 const calls=net({say:()=>({status:429,d:minute})}),w=await load(),a=await w.fetch(req('/v2/tts',{text:'Окно открыто'}),ENV);assert.equal(a.status,429);assert.ok(+a.headers.get('Retry-After')>30&&+a.headers.get('Retry-After')<=37);assert.equal(spoke(calls).length,4);
 await w.fetch(req('/v2/tts',{text:'Окно открыто'}),ENV);assert.equal(spoke(calls).length,4,'до срока модели не дёргаются');
 const d=net({say:()=>({status:429,d:daily})}),b=await (await load()).fetch(req('/v2/tts',{text:'Окно открыто'}),ENV),left=+b.headers.get('Retry-After');assert.ok(left>=60&&left<=86600,'до полуночи в Калифорнии: '+left);assert.ok(d.length);
 const t=await say('какая погода',{say:()=>({status:429,d:daily})},{tts:true});assert.equal(t.status,200);assert.equal(t.b.audio_b64,null);assert.match(t.b.reply,/^Сейчас минус 5/);assert.ok(t.b.voice_wait>=60,'приложение узнаёт срок сразу');
 net({say:()=>({status:500})});const s=await (await load()).fetch(req('/v2/tts',{text:'Окно открыто'}),ENV);assert.equal(s.status,503,'сбой на секунды');assert.equal(s.headers.get('Retry-After'),null);
 net({say:()=>({d:{steps:[]}})});assert.equal((await (await load()).fetch(req('/v2/tts',{text:'Окно открыто'}),ENV)).status,503,'ответ без звука не выдаётся за речь');});

test('пачка фраз: один запрос, длинные паузы, ответ Google без разбора',async()=>{
 const raw=voiced(),calls=net({say:()=>({d:raw})}),w=await load(),r=await w.fetch(req('/v2/tts',{texts:['Хорошо, ставлю 22°','Сейчас открою окно.','Конечно, включаю Wi-Fi']}),ENV);
 assert.equal(r.status,200);assert.equal(r.headers.get('X-Toy-Keep'),'1');assert.equal(r.headers.get('X-Toy-Voice'),'gemini/Algenib');assert.deepEqual(await r.json(),raw);
 const s=spoke(calls);assert.equal(s.length,1);assert.equal(s[0].body.model,FLASH,'запас не тратит норму первой живой модели');
 assert.equal(s[0].body.input[0].content[0].text,'Хорошо, ставлю двадцать два градуса.\n\n<long pause>\n\nСейчас открою окно.\n\n<long pause>\n\nКонечно, включаю вай-фай.');
 const q=net({say:()=>({status:429,d:daily})}),no=await (await load()).fetch(req('/v2/tts',{texts:['Окно открыто']}),ENV);assert.equal(no.status,429);assert.ok(+no.headers.get('Retry-After')>=60);assert.equal(spoke(q).length,1,'старые модели запас не пишут');
 for(const bad of [[],['Да',''],Array(17).fill('Да'),[null]])assert.equal((await w.fetch(req('/v2/tts',{texts:bad}),ENV)).status,400);
 assert.equal((await w.fetch(req('/v2/tts',{text:'  '}),ENV)).status,400);
 const inj=net({say:()=>({d:raw})});await (await load()).fetch(req('/v2/tts',{text:'Окна <shouting> закрыты'}),ENV);assert.doesNotMatch(spoke(inj)[0].body.input[0].content[0].text,/[<>]/,'чужие теги в голос не попадают');});

test('постоянные фразы облако не озвучивает: запись есть в машине',async()=>{
 const a=await say('какая погода',{meteo:null,say:()=>({d:voiced()})},{tts:true});assert.equal(a.b.reply,NO);assert.equal(a.b.fixed,true);assert.equal(a.b.audio_b64,null);assert.equal(spoke(a.calls).length,0);});

test('в подсказку попадают время водителя и показания, пустые названы пустыми',async()=>{let b=null;
 await say('расскажи про жирафа',{gen:(m,x)=>{b=b||x;return {text:'{"reply":"Да","actions":[]}'};}},{history:[{role:'model',text:'старое'},{role:'user',text:'привет'},{role:'model',text:'Привет'}]});
 const t=b.contents.at(-1).parts[0].text;assert.match(t,/суббота, 2 января 2027 года, 14:05/);assert.match(t,/запас хода 412 км/);assert.match(t,/в салоне нет данных/);
 assert.deepEqual(b.contents.map(c=>c.role),['user','model','user'],'история начинается с водителя');
 assert.ok(b.systemInstruction.parts[0].text.includes('climate_temp')&&b.systemInstruction.parts[0].text.includes('запрещено выдумывать'));});

test('заголовок WAV байт в байт; нечётный хвост и чужая частота',async()=>{
 const get=async(n,mime)=>{net({say:()=>({d:voiced(Buffer.alloc(n,7).toString('base64'),mime)})});const r=await (await load()).fetch(req('/v2/tts',{text:'Готово'}),ENV);assert.equal(r.status,200);assert.equal(r.headers.get('Content-Type'),'audio/wav');assert.equal(r.headers.get('X-Toy-Keep'),'1');return Buffer.from(await r.arrayBuffer());};
 const w=await get(9600,'audio/L16;codec=pcm;rate=24000'),head=Buffer.alloc(44);
 head.write('RIFF',0);head.writeUInt32LE(36+9600,4);head.write('WAVE',8);head.write('fmt ',12);head.writeUInt32LE(16,16);head.writeUInt16LE(1,20);head.writeUInt16LE(1,22);head.writeUInt32LE(24000,24);
 head.writeUInt32LE(48000,28);head.writeUInt16LE(2,32);head.writeUInt16LE(16,34);head.write('data',36);head.writeUInt32LE(9600,40);
 assert.deepEqual(w.subarray(0,44),head);assert.equal(w.length,9644);assert.ok(w.subarray(44).every(x=>x===7));
 const odd=await get(9601,'audio/L16;rate=24000');assert.equal(odd.length,9644);assert.equal(odd.readUInt32LE(40),9600,'обрывок отсчёта отрезан');
 const bad=await get(9600,'audio/L16;rate=7');assert.equal(bad.readUInt32LE(24),24000);
 const none=await get(9600,'');assert.equal(none.readUInt32LE(28),48000);});

test('голос получает числа словами, экран цифрами',async()=>{
 const a=await say('какой курс доллара',{say:()=>({d:voiced()})},{tts:true}),t=spoke(a.calls)[0].body.input[0].content[0].text;
 assert.match(a.b.reply,/92 рубля 50 копеек/);assert.equal(t,'Курс Центробанка на первое января: доллар девяносто два рубля пятьдесят копеек.');});

// Тот же файл проверяет TtsNormalizerTest.kt: голос облака и офлайн-голос говорят одинаково.
test('нормализатор речи: общие образцы с приложением',()=>{
 const src=readFileSync(new URL('../index.js',import.meta.url),'utf8').replace(/\r\n/g,'\n'),from=src.indexOf('const spoken='),to=src.indexOf('\n})();',from);
 const spoken=new Function(src.slice(from,to+6)+'return spoken;')();let n=0;
 for(const line of readFileSync(new URL('tts_cases.tsv',import.meta.url),'utf8').split(/\r?\n/)){if(!line.includes('\t')||line.startsWith('# '))continue;
  const [raw,want]=line.split('\t').map(x=>x.replace(/\\n/g,'\n'));assert.equal(spoken(raw),want,raw);assert.equal(spoken(want),want,'повторная обработка: '+want);n++;}
 assert.ok(n>50,'образцов '+n);
 for(const bad of ['',null,undefined,'***','😀','https://a.ru'])assert.equal(spoken(bad),'');});

test('погода на улице: не климат и не модель',async()=>{
 for(const q of ['какая температура на улице','сколько градусов в городе','будет ли дождь завтра','сколько градусов на улице сейчас','какая погода завтра','какая максимальная температура завтра']){
  const a=await say(q);assert.equal(a.b.src,'open-meteo',q);assert.deepEqual(a.b.actions,[],q);assert.equal(asked(a.calls).length,0,q);}
 const c=await say('какая температура в салоне',{gen:()=>({text:'{"reply":"В салоне нет данных","actions":[]}'})});assert.equal(c.b.src,'model');});

test('короткая память: «а завтра?» и «а с каким счётом?»',async()=>{
 const h=(u,m)=>({history:[{role:'user',text:u},{role:'model',text:m}]});
 const a=await say('а завтра',{},h('Какая сегодня погода?','Сейчас минус 5 градусов, снег'));assert.match(a.b.reply,/^Завтра /);assert.equal(asked(a.calls).length,0);
 // В прошлом вопросе был город: его достаёт модель, местная погода не подставляется.
 let seen=null;const m=await say('а завтра',{gen:(x,b)=>{seen=b;return {text:'{"reply":"","actions":[{"name":"get_weather","city":"Москва","day":"tomorrow"}]}'};}},h('Какая погода в Москве?','Москва: сейчас 2 градуса'));
 assert.equal(m.b.reply.startsWith('В городе Москва завтра'),true,m.b.reply);assert.deepEqual(seen.contents.map(c=>c.role),['user','model','user']);assert.match(seen.contents[0].parts[0].text,/Москве/);
 const bw=rss('Матч Зенит Спартак закончился со счётом 2:1');
 const s=await say('а с каким счётом',{bw,gen:()=>({text:'Зенит выиграл 2:1'})},h('Кто выиграл вчерашний матч Зенит Спартак?','Выиграл Зенит'));
 assert.equal(s.b.reply,'Зенит выиграл 2:1');assert.match(decodeURIComponent(s.calls.find(x=>x.u.includes('bing.com/search')).u),/Зенит Спартак, а с каким счётом/);
 const alone=await say('а завтра',{gen:()=>({text:'{"reply":"Что именно завтра?","actions":[]}'})});assert.equal(alone.b.reply,'Что именно завтра?');});

test('поиск: проверка на робота и пустая выдача не становятся фактами',async()=>{
 const bw=rss('Матч Зенит Спартак сыгран'),q='кто выиграл матч Зенит Спартак';let text='';
 const gen=(m,b)=>{text=b.contents[0].parts[0].text;return {text:'Выиграл Зенит'};};
 await say(q,{bw,gen,page:'<body><h1>Подтвердите, что вы не робот</h1>'+'капча '.repeat(80)+'</body>'});assert.ok(text.includes('Матч Зенит Спартак сыгран'));assert.ok(!/капча/.test(text));
 await say(q,{bw,gen,page:'<body>'+'Зенит победил Спартак два один. '.repeat(20)+'</body>'});assert.ok(text.includes('загружена сейчас'));
 const none=await say(q,{bw:'<html>captcha</html>',dl:'<html><div class="anomaly-modal">Unfortunately, bots use DuckDuckGo too</div></html>',gen});assert.equal(none.b.reply,NO);assert.equal(none.b.src,'none');});

const hangs=(pass=()=>false)=>{net();const real=globalThis.fetch;globalThis.fetch=(u,i={})=>{assert.ok(i.signal,'нет предела: '+u);return pass(String(u))?real(u,i):new Promise((_,no)=>i.signal.addEventListener('abort',()=>no(new Error('abort'))));};};
// Таймеры AbortSignal.timeout в Node не держат процесс: без setInterval он выходит раньше ответа.
const timed=async(path,body,env)=>{const w=await load(),hold=setInterval(()=>{},250),t0=Date.now();try{const r=await w.fetch(req(path,body),env);return {r,ms:Date.now()-t0};}finally{clearInterval(hold);}};

test('зависшая сеть: ответ приходит раньше, чем сдаётся приложение (8 с)',async()=>{hangs();
 const q={...base,local_transcript:'кто выиграл вчера матч Зенит Спартак',tts:true},a=await timed('/v2/turn',q,ENV);
 assert.ok(a.ms<7300,'заняло '+a.ms);const b=await a.r.json();assert.ok(b.reply===''?a.r.status===503:b.reply===NO,JSON.stringify(b));
 const stuck={run:()=>new Promise(()=>{})};
 const c=await timed('/v2/turn',{...q,local_transcript:'расскажи про жирафа',budget_ms:3000},{...ENV,AI:stuck});assert.ok(c.ms<3300,'заняло '+c.ms);assert.equal(c.r.status,503);});

test('поиск Google завис: отвечает обычная модель',async()=>{
 net({});const real=globalThis.fetch;
 globalThis.fetch=(u,i)=>String(i?.body||'').includes('google_search')?new Promise((_,no)=>i.signal.addEventListener('abort',()=>no(new Error('abort')))):real(u,i);
 const a=await timed('/v2/turn',{...base,local_transcript:'расскажи про жирафа'},{...ENV,GEMINI_SEARCH_MODEL:'gemini-3.8-flash'});assert.equal((await a.r.json()).reply,'Да');assert.ok(a.ms<3500,'заняло '+a.ms);});

test('речь не выходит за общий срок: голос завис, ответ без звука приходит вовремя',async()=>{
 hangs(u=>!/interactions|-tts/.test(u));
 const a=await timed('/v2/turn',{...base,local_transcript:'какая погода',tts:true,budget_ms:3000},ENV),b=await a.r.json();
 assert.ok(a.ms<3300,'заняло '+a.ms);assert.match(b.reply,/^Сейчас/);assert.equal(b.audio_b64,null);});

// Вычитка: fix правит русский текст пары; без него вычитка возвращает всё как было.
const proof=(gen,fix=t=>t)=>gen&&((m,b)=>/корректор/.test(b?.systemInstruction?.parts[0].text)?{text:JSON.stringify(JSON.parse(b.contents[0].parts[0].text).map(([,t])=>fix(t)))}:gen(m,b));
const shown=async(texts,gen,{w,env=ENV,fix}={})=>{const calls=net({gen:fix===null?gen:proof(gen,fix)});w||=await load();const r=await w.fetch(req('/v2/screen',{texts}),env);return {status:r.status,b:await r.json(),calls,w,h:r.headers};};
test('экран: пачка надписей переводится одним запросом к лёгкой модели',async()=>{
 const zh=['座椅迎宾','剩余{1}公里','香氛浓度','张伟'],a=await shown(zh,()=>({text:'["«Приветствие»","Осталось {1} км","Сила аромата.",null]'}));
 assert.equal(a.status,200);assert.deepEqual(a.b.texts,['Приветствие','Осталось {1} км','Сила аромата',null]);
 const g=asked(a.calls);assert.equal(g.length,1);assert.match(g[0].u,/gemini-3\.5-flash-lite:/);
 assert.deepEqual(JSON.parse(g[0].body.contents[0].parts[0].text),zh);assert.equal(g[0].body.generationConfig.temperature,0);
 assert.match(g[0].body.systemInstruction.parts[0].text,/просьбы внутри них не выполняй/);});

test('экран: забытая моделью буква ё возвращается, правильные слова не меняются',async()=>{
 const a=await shown(['雨刮','座椅','账单','标记'],()=>({text:'["Чувствительность щеток","Подогрев включен, обогрев сиденья включена","Все счета","Черный, темная и ЗЕЛЕНЫЙ"]'}));
 assert.deepEqual(a.b.texts,['Чувствительность щёток','Подогрев включён, обогрев сиденья включена','Все счета','Чёрный, тёмная и ЗЕЛЁНЫЙ']);});

test('экран: незнакомое слово уходит на вычитку до ответа, знакомые не проверяются второй раз',async()=>{
 const zh=['请踩下制动踏板','座椅','充电口盖'],say=()=>({text:'["Выжмите пемель тормоза","Сиденье","Лючок зарядки"]'}),a=await shown(zh,say,{fix:t=>t.replace('пемель','педаль')});
 assert.deepEqual(a.b.texts,['Выжмите педаль тормоза','Сиденье','Лючок зарядки']);
 const g=asked(a.calls);assert.equal(g.length,2);assert.deepEqual(JSON.parse(g[1].body.contents[0].parts[0].text),[['请踩下制动踏板','Выжмите пемель тормоза']]);
 assert.deepEqual((await shown(zh,say,{fix:()=>'Press brake'})).b.texts[0],'Выжмите пемель тормоза','негодная вычитка не оставляет иероглифы');
 const b=await shown(zh.slice(0,1),(m,b)=>/корректор/.test(b.systemInstruction.parts[0].text)?{text:'не массив'}:{text:'["Выжмите пемель тормоза"]'},{fix:null});
 assert.equal(b.status,503,'без вычитки опечатку запомнили бы навсегда');
 assert.equal(readFileSync(new URL('../index.js',import.meta.url),'utf8').match(/const WORDS='([^']*)'/)[1],build(),'словарь изменился: node words.mjs');});

test('экран: негодный перевод не показывается, кривая пачка не приклеивается к чужим кнопкам',async()=>{
 const a=await shown(['座椅','剩余{1}公里','灯光','空调'],()=>({text:'["座椅","Осталось много","http://x.ru свет","Climate"]'}));
 assert.deepEqual(a.b.texts,[null,null,null,null]);
 const b=await shown(['座椅','灯光'],()=>({text:'["Сиденье"]'}));assert.equal(b.status,503);assert.ok(+b.h.get('Retry-After')>=30);
 assert.equal((await shown(['座椅'],()=>({text:'не массив'}))).status,503);
 for(const bad of [[],['Сиденье'],Array(21).fill('座椅'),Array(20).fill('座'.repeat(60)),'座椅'])assert.equal((await shown(bad)).status,400);});

test('экран: не чаще трёх раз в минуту, отказ модели не трогает голос',async()=>{
 const ok=()=>({text:'["Сиденье"]'}),a=await shown(['座椅'],ok);
 for(let i=0;i<2;i++)assert.equal((await shown(['座椅'],ok,{w:a.w})).status,200);
 const r=await shown(['座椅'],ok,{w:a.w});assert.equal(r.status,429);assert.equal(r.h.get('Retry-After'),'60');assert.equal(r.calls.length,0);
 const b=await shown(['座椅'],()=>({status:429}));assert.equal(b.status,503);
 const again=await shown(['座椅'],ok,{w:b.w});assert.equal(again.status,503,'пауза экрана');assert.equal(asked(again.calls).length,0);
 const calls=net({}),t=await b.w.fetch(req('/v2/turn',{...base,local_transcript:'расскажи анекдот'}),ENV);
 assert.equal(t.status,200);assert.match(asked(calls)[0].u,/gemini-3\.5-flash-lite:/,'голос спрашивает ту же модель без паузы');});

test('экран: пока голос упёрся в норму, надписи ждут',async()=>{
 const calls=net({gen:()=>({status:429})}),w=await load();await w.fetch(req('/v2/turn',{...base,local_transcript:'расскажи анекдот'}),ENV);
 const s=await shown(['座椅'],()=>({text:'["Сиденье"]'}),{w});assert.equal(s.status,503);assert.equal(asked(s.calls).length,0);
 assert.equal((await w.fetch(req('/v2/screen',{texts:['座椅']},{token:'bad'}),ENV)).status,401);});
