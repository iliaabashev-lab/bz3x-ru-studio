// Слова, которые модель пишет правильно: все русские слова словаря магнитолы, сжатые в фильтр Блума. По нему /v2/screen
// узнаёт незнакомое слово и отдаёт надпись на вычитку. После правки словаря: node words.mjs (перепишет строку WORDS в index.js).
import {readFileSync,writeFileSync} from 'node:fs';
import {fileURLToPath} from 'node:url';
const at=p=>fileURLToPath(new URL(p,import.meta.url));
export const BITS=1<<17,HASHES=10;
export const words=()=>{const all=new Set();
 for(const line of readFileSync(at('../android/app/src/main/assets/zh-ru.tsv'),'utf8').split('\n')){
  const i=line.indexOf('\t');if(i>0)for(const w of line.slice(i+1).match(/[А-Яа-яЁё]{2,}/g)||[])all.add(w.toLowerCase().replace(/ё/g,'е'));}
 return all;};
export const build=()=>{const b=Buffer.alloc(BITS/8);
 for(const w of words()){let h=2166136261,g=5381;for(let i=0;i<w.length;i++){const c=w.charCodeAt(i);h=Math.imul(h^c,16777619)>>>0;g=(Math.imul(g,33)+c)>>>0;}
  for(let i=0;i<HASHES;i++){const n=(h+Math.imul(i,g|1))>>>0&BITS-1;b[n>>3]|=1<<(n&7);}}
 return b.toString('base64');};
if(process.argv[1]===at('./words.mjs')){const f=at('./index.js'),s=readFileSync(f,'utf8'),t=s.replace(/const WORDS='[^']*'/,`const WORDS='${build()}'`);
 if(!/const WORDS='[^']{9}/.test(t))throw new Error('в index.js нет строки WORDS');writeFileSync(f,t);console.log('слов '+words().size);}
