// Тесты /v2 без сети: Google, Azure, Open-Meteo, ЦБ и поиск отвечают заготовками.
import test from 'node:test';
import assert from 'node:assert/strict';

const TOKEN='test-token-0123456789abcdef',ENV={GEMINI_API_KEY:'k',TOY_TOKEN:TOKEN};
const NO='Точных актуальных данных сейчас не нашёл';
let serial=0;
const load=async()=>(await import('../index.js?v2='+(++serial))).default;
const WAVB='UklGR'+'A'.repeat(9000),MP3=new Uint8Array(900).fill(1);MP3[0]=255;MP3[1]=243;
const meteo={current:{temperature_2m:-5.2,weather_code:73,wind_speed_10m:3.1},daily:{weather_code:[73,0,61],temperature_2m_max:[-3,1,2],temperature_2m_min:[-9,-4,-1],precipitation_probability_max:[70,5,80],wind_speed_10m_max:[4,2,5]}};
function net(o={}){const calls=[];
 globalThis.fetch=async(input,init={})=>{const u=String(input),body=typeof init.body==='string'&&init.body[0]==='{'?JSON.parse(init.body):init.body;calls.push({u,body,h:init.headers});
  if(u.includes('/v1beta/models?'))return Response.json({models:(o.models||['gemini-3.5-flash-lite','gemini-3.8-flash']).map(m=>({name:'models/'+m,supportedGenerationMethods:['generateContent']}))});
  if(u.includes(':generateContent')){const m=u.split('/models/')[1].split(':')[0],r=o.gen?o.gen(m,body):{text:'{"reply":"Да","actions":[]}'};
   if(r.status)return Response.json({error:{}},{status:r.status});
   return Response.json({candidates:[{content:{parts:[{text:r.text}]},groundingMetadata:r.grounded?{groundingChunks:[{}]}:undefined}]});}
  if(u.includes('/v1beta/interactions'))return o.gtts?Response.json(o.gtts):new Response('{}',{status:429});
  if(u.includes('tts.speech.microsoft.com'))return o.azure?new Response(o.azure):new Response('',{status:401});
  if(u.includes('geocoding-api'))return Response.json(o.geo||{results:[{latitude:55.75,longitude:37.62,name:'Москва'}]});
  if(u.includes('api.open-meteo.com'))return o.meteo===null?new Response('',{status:500}):Response.json(o.meteo||meteo);
  if(u.includes('cbr-xml-daily'))return o.cbr===null?new Response('',{status:500}):Response.json(o.cbr||{Date:'2027-01-01T11:30:00+03:00',Valute:{USD:{Value:92.5,Nominal:1},EUR:{Value:100.123,Nominal:1},CNY:{Value:12.7,Nominal:1}}});
  if(u.includes('wikipedia.org'))return Response.json({});
  if(u.includes('bing.com/search'))return new Response(o.bw||'');
  if(u.includes('bing.com/news'))return new Response(o.bn||'');
  return new Response('',{status:404});};
 return calls;}
const rss=(...t)=>'<rss>'+t.map(x=>'<item><title>'+x+'</title><link>https://site.example/'+encodeURIComponent(x)+'</link><description>'+x+'</description><pubDate>Fri, 01 Jan 2027 10:00:00 GMT</pubDate></item>').join('')+'</rss>';
const req=(path,body,{token=TOKEN,method='POST',device='dev-0001-abcd'}={})=>new Request('https://toy.example'+path,{method,headers:{'Content-Type':'application/json','CF-Connecting-IP':'10.0.0.1','X-Toy-Client':'toy-android/2.0.0',Authorization:'Bearer '+token,'X-Device-Id':device},body:method==='POST'?JSON.stringify(body):undefined});
const base={lat:58.14,lon:52.66,city:'Глазов',default_city:'Глазов',tz_offset_min:240,local_iso_time:'2027-01-02T14:05:00+04:00',speed:0,range_km:412,soc:78,interior_temp:null,tts:false};
const say=async(text,o={},extra={},env=ENV)=>{const calls=net(o),w=await load(),r=await w.fetch(req('/v2/turn',{...base,local_transcript:text,...extra}),env);return {status:r.status,b:await r.json(),calls,w};};
const asked=c=>c.filter(x=>x.u.includes(':generateContent'));

test('доступ: токен, метод, маршрут, тело',async()=>{net();const w=await load();
 assert.equal((await w.fetch(req('/v2/turn',{},{token:'bad'}),ENV)).status,401);
 assert.equal((await w.fetch(req('/v2/turn',null,{method:'GET'}),ENV)).status,405);
 assert.equal((await w.fetch(req('/v2/nope',{}),ENV)).status,404);
 assert.equal((await w.fetch(req('/v2/turn',[]),ENV)).status,400);
 const h=await (await w.fetch(new Request('https://toy.example/v2/health'),{...ENV,AI:{}})).json();
 assert.deepEqual(h,{ok:true,v:2,key:true,toy:true,ai:true,voice:'gemini/Charon'});});

test('погода: точные цифры Open-Meteo, модель не зовётся',async()=>{
 const a=await say('Какая сейчас погода?');
 assert.equal(a.b.reply,'Сейчас минус 5 градусов, снег, ветер 3 метра в секунду. За день от минус 9 до минус 3 градусов, вероятность осадков 70 процентов');
 assert.equal(a.b.src,'open-meteo');assert.equal(asked(a.calls).length,0);
 assert.equal((await say('погода завтра')).b.reply,'Завтра ясно, от минус 4 до 1 градуса, ветер 2 метра в секунду');
 assert.equal((await say('будет ли дождь послезавтра')).b.reply,'Послезавтра дождь, от минус 1 до 2 градусов, вероятность осадков 80 процентов, ветер 5 метров в секунду');
 assert.equal((await say('какая погода',{meteo:null})).b.reply,NO,'служба молчит: честный отказ');
 const noGps=await say('какая погода',{geo:{results:[{latitude:58.1,longitude:52.6,name:'Глазов'}]}},{lat:null,lon:null});
 assert.match(noGps.b.reply,/^Глазов: сейчас минус 5/,'без координат город назван вслух');});

test('погода в другом городе: действие модели выполняет воркер',async()=>{
 const a=await say('Какая завтра погода в Москве?',{gen:()=>({text:'{"transcript":"Какая завтра погода в Москве?","reply":"","actions":[{"name":"get_weather","city":"Москва","day":"tomorrow"}]}'})});
 assert.match(a.b.reply,/^Москва: завтра ясно/);assert.deepEqual(a.b.actions,[]);
 const lie=await say('Какая завтра погода в Москве?',{gen:()=>({text:'{"reply":"Завтра в Москве плюс 20","actions":[]}'})});
 assert.equal(lie.b.reply,NO,'выдуманная моделью погода не звучит, местная вместо чужой не подставляется');});

test('курс валют: ЦБ напрямую',async()=>{const a=await say('какой курс доллара');
 assert.equal(a.b.reply,'Курс ЦБ на 1 января: доллар 92,50 рубля');assert.equal(asked(a.calls).length,0);
 assert.match((await say('курс евро и юаня')).b.reply,/евро 100,12 рубля, юань 12,70 рубля/);
 assert.equal((await say('какой курс доллара',{cbr:null,gen:()=>({text:'Доллар стоит 30 рублей'})})).b.reply,NO,'ЦБ молчит, поиск пуст: память модели не звучит');});

test('свежий вопрос: ответ только из найденного',async()=>{
 const bw=rss('Зенит выиграл у Спартака 2:1 в матче чемпионата');let prompt='';
 const a=await say('кто выиграл вчера матч Зенит Спартак',{bw,gen:(m,b)=>{prompt=JSON.stringify(b);return {text:'Зенит победил Спартак со счётом 2:1. [1]'};}});
 assert.equal(a.b.reply,'Зенит победил Спартак со счётом 2:1.');assert.equal(a.b.src,'web');assert.ok(prompt.includes('Зенит выиграл у Спартака'));
 const empty=await say('кто выиграл вчера матч Зенит Спартак',{gen:()=>({text:'{"reply":"Выиграл Зенит 5:0","actions":[]}'})});
 assert.equal(empty.b.reply,NO);
 const none=await say('кто выиграл вчера матч Зенит Спартак',{bw,gen:()=>({text:NO+'.'})});assert.equal(none.b.reply,NO);});

test('поиск Google: берётся 2.5 Flash-Lite, без responseMimeType; 429 запоминается и не повторяется',async()=>{
 const models=['gemini-2.5-flash-lite','gemini-3.5-flash-lite'];let b1=null;
 const a=await say('кто сейчас президент Франции',{models,gen:(m,b)=>{b1=b1||{m,b};return {text:'Вот ответ:\n```json\n{"transcript":"кто сейчас президент Франции","reply":"По данным на январь 2027 года, имя из поиска.","actions":[],}\n```',grounded:true};}});
 assert.equal(b1.m,'gemini-2.5-flash-lite');assert.ok(b1.b.tools[0].google_search);assert.equal(b1.b.generationConfig.responseMimeType,undefined);
 assert.equal(a.b.src,'google');assert.equal(a.b.reply,'По данным на январь 2027 года, имя из поиска.');
 const gen=(m,b)=>b.tools?{status:429}:{text:'{"reply":"Москва, столица России","actions":[]}'};
 const c=await say('назови столицу России',{models,gen});assert.equal(c.b.reply,'Москва, столица России');
 const calls=net({models,gen});await c.w.fetch(req('/v2/turn',{...base,local_transcript:'назови столицу Италии'}),ENV);
 const again=asked(calls).filter(x=>x.body.tools&&x.u.includes('2.5-flash-lite'));assert.equal(again.length,0);});

test('звук уходит в модель одним запросом, без Whisper',async()=>{let parts=null;
 const a=await say('',{gen:(m,b)=>{parts=parts||b.contents.at(-1).parts;return {text:'{"transcript":"закрой окна и включи подогрев","reply":"Закрываю окна и включаю подогрев","actions":[{"name":"window","value":0,"zone":"all"},{"name":"seat_heat","value":2}]}'};}},{audio_b64:WAVB});
 assert.deepEqual(parts[1].inline_data,{mime_type:'audio/wav',data:WAVB});
 assert.deepEqual(a.b.actions,[{name:'window',value:0,zone:'all'},{name:'seat_heat',value:2}]);assert.equal(a.b.transcript,'закрой окна и включи подогрев');
 const e=await say('',{},{audio_b64:null});assert.equal(e.b.reply,'');assert.equal(asked(e.calls).length,0,'пустой запрос модель не тратит');});

test('действия проверяются строго',async()=>{const act=async list=>(await say('сделай что-нибудь этакое',{gen:()=>({text:JSON.stringify({reply:'Делаю',actions:list})})})).b;
 const r=await act([{name:'climate_temp',value:45}]);assert.deepEqual(r.actions,[]);assert.equal(r.reply,'Могу от 16 до 32');
 assert.equal((await act([{name:'reboot'}])).reply,'Такого я не умею');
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

test('речь: Azure с ключом, иначе Gemini, иначе null без поломки ответа',async()=>{
 const A={...ENV,AZURE_SPEECH_KEY:'a',AZURE_SPEECH_REGION:'northeurope'};
 const a=await say('какая погода',{azure:MP3},{tts:true},A);assert.equal(Buffer.from(a.b.audio_b64,'base64').length,900);assert.equal(a.b.voice,'azure/ru-RU-DmitryNeural');assert.equal(a.b.cache,true);
 const sent=a.calls.find(x=>x.u.includes('tts.speech'));assert.match(sent.u,/^https:\/\/northeurope\.tts/);assert.equal(sent.h['X-Microsoft-OutputFormat'],'audio-24khz-48kbitrate-mono-mp3');
 const pcm=Buffer.alloc(4800).toString('base64'),gt={steps:[{type:'model_output',content:[{type:'audio',mime_type:'audio/l16;rate=24000',data:pcm}]}]};
 const g=await say('какая погода',{gtts:gt},{tts:true});const wav=Buffer.from(g.b.audio_b64,'base64');assert.equal(wav.toString('ascii',0,4),'RIFF');assert.equal(wav.readUInt32LE(24),24000);assert.equal(wav.length,4844);
 const spare=await say('какая погода',{gtts:gt},{tts:true},A);assert.equal(spare.b.voice,'gemini/Charon');assert.equal(spare.b.cache,false,'запасной голос в кэш не идёт');
 const no=await say('какая погода',{},{tts:true});assert.equal(no.status,200);assert.equal(no.b.audio_b64,null);assert.match(no.b.reply,/^Сейчас минус 5/);});

test('/v2/tts: звук, имя голоса, экранирование, отказ',async()=>{const A={...ENV,AZURE_SPEECH_KEY:'a',AZURE_SPEECH_REGION:'northeurope',TTS_VOICE:"x' onload='"};
 const calls=net({azure:MP3}),w=await load(),r=await w.fetch(req('/v2/tts',{text:'Окна <закрыты> & "всё"'}),A);
 assert.equal(r.headers.get('Content-Type'),'audio/mpeg');assert.equal(r.headers.get('X-Toy-Voice'),'azure/ru-RU-DmitryNeural','чужое имя голоса не принимается');assert.equal((await r.arrayBuffer()).byteLength,900);
 assert.ok(calls[0].body.includes('Окна &lt;закрыты&gt; &amp; &quot;всё&quot;'));
 assert.equal((await w.fetch(req('/v2/tts',{text:'  '}),A)).status,400);
 net();assert.equal((await (await load()).fetch(req('/v2/tts',{text:'Готово'}),ENV)).status,503);});

test('в подсказку попадают время водителя и показания, пустые названы пустыми',async()=>{let b=null;
 await say('расскажи про жирафа',{gen:(m,x)=>{b=b||x;return {text:'{"reply":"Да","actions":[]}'};}},{history:[{role:'model',text:'старое'},{role:'user',text:'привет'},{role:'model',text:'Привет'}]});
 const t=b.contents.at(-1).parts[0].text;assert.match(t,/суббота, 2 января 2027 года, 14:05/);assert.match(t,/запас хода 412 км/);assert.match(t,/в салоне нет данных/);
 assert.deepEqual(b.contents.map(c=>c.role),['user','model','user'],'история начинается с водителя');
 assert.ok(b.systemInstruction.parts[0].text.includes('climate_temp')&&b.systemInstruction.parts[0].text.includes('запрещено выдумывать'));});

test('зависшая сеть: ответ приходит раньше, чем сдаётся приложение (8 с)',async()=>{net();const w=await load();
 const hang=globalThis.fetch;globalThis.fetch=(u,i={})=>String(u).includes('/v1beta/models?')?hang(u,i):new Promise((_,no)=>i.signal?.addEventListener('abort',()=>no(new Error('abort'))));
 // Таймеры AbortSignal.timeout в Node не держат процесс: без этого он выходит раньше ответа.
 const hold=setInterval(()=>{},500),t0=Date.now(),r=await w.fetch(req('/v2/turn',{...base,local_transcript:'кто выиграл вчера матч Зенит Спартак',tts:true}),ENV);clearInterval(hold);
 assert.ok(Date.now()-t0<7900,'заняло '+(Date.now()-t0));const b=await r.json();assert.equal(r.status,503);assert.equal(b.error,'brain');assert.equal(b.reply,'');});
