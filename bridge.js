// Routes the page's server calls to the Android code.
(()=>{
const real=window.fetch.bind(window),waiting={};let n=0;
window.__info=(id,data)=>{waiting[id]?.(data);delete waiting[id]};
const json=(d,s=200)=>new Response(JSON.stringify(d),{status:s});
window.fetch=async(path,opt={})=>{
  const p=String(path);if(!p.startsWith('api/'))return real(path,opt);
  const body=opt.body?JSON.parse(opt.body):{};
  if(p==='api/info')return new Promise(ok=>{waiting[++n]=d=>ok(json(d,d.error?502:200));Android.info(n,body.url)});
  if(p==='api/jobs'){const id=Android.start(body.url,body.quality,body.format);return id?json({id},202):json({error:'Busy or unsupported link'},429)}
  const [,,id,file]=p.split('/');
  if(file)return real('/dl/'+id,{signal:opt.signal});
  if(opt.method==='DELETE'){Android.cancel(id);return json({ok:true})}
  const st=JSON.parse(Android.status(id));
  if(st.error==='HTTP 429')st.error=appLoc==='en-GB'?'YouTube is temporarily limiting your connection. Switch between Wi-Fi and mobile data, or try again later.':'YouTube সাময়িকভাবে আপনার সংযোগে সীমা দিয়েছে। Wi-Fi ও মোবাইল ডেটা বদলান, অথবা কিছুক্ষণ পরে চেষ্টা করুন।';
  return json(st);
};
// Tells the share popup and notifications which language to use.
Android.setLang(localStorage.getItem('trisave_lang')==='bn'?'bn':'en');
// Adds downloads made from the share popup to History.
window.__sync=()=>{
  if(document.readyState!=='complete')return;
  try{
    const added=JSON.parse(Android.takeHistory());
    // Private mode keeps no history.
    if(!added.length||document.querySelector('[aria-label="প্রাইভেট মোড"]')?.classList.contains('on'))return;
    const all=[...added,...JSON.parse(localStorage.getItem('trisave_activity')||'[]')].sort((a,b)=>b.at-a.at);
    localStorage.setItem('trisave_activity',JSON.stringify(all.slice(0,100)));
    window.renderActivity?.();
  }catch(e){}
};
addEventListener('load',window.__sync);
// The app already saves every download to Download/TriSave.
const click=HTMLAnchorElement.prototype.click;
HTMLAnchorElement.prototype.click=function(){if(this.download&&this.href.startsWith('blob:'))return toast(appLoc==='en-GB'?'Saved in Download/TriSave':'Download/TriSave ফোল্ডারে আছে');click.call(this)};
if(navigator.serviceWorker)navigator.serviceWorker.register=()=>new Promise(()=>{});
})();
