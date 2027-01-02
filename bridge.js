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
  if(file){
    const f=JSON.parse(Android.jobFile(id)||'null');
    if(!f)return json({error:'Not found'},404);
    // A stand-in with the real size, so large videos are never loaded into memory.
    const blob=new Blob([],{type:f.type});Object.defineProperty(blob,'size',{value:f.size});
    return{ok:true,headers:{get:()=>encodeURIComponent(f.name)},blob:async()=>blob};
  }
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
// The Files page keeps only a link to each download, not a second copy of the video.
const linkFiles=()=>{
  const raw=window.dbRequest,play=window.playVideo;
  // Large videos open in the phone's video player.
  window.playVideo=async id=>{
    await openTriDB();
    const x=await raw('readonly',s=>s.get(id));
    if(x?.media&&x.size>300*1048576)return Android.openMedia(x.media);
    return play?.(id);
  };
  window.dbRequest=async(mode,action)=>{
    let op,arg;
    const rec=n=>v=>{op=n;arg=v};
    try{action({get:rec('get'),put:rec('put'),delete:rec('delete'),getAll:rec('getAll')})}catch(e){op=null}
    const find=()=>raw('readonly',s=>s.get(arg));
    if(op==='put'){
      const media=arg.media||(arg.blob&&Android.mediaFor(arg.name,String(arg.size)));
      if(media){const{blob,...rest}=arg;return raw(mode,s=>s.put({...rest,media}))}
    }
    if(op==='get'){
      const x=await find();
      if(x?.media){const r=await real('/media/'+encodeURIComponent(x.media));if(!r.ok){toast(appLoc==='en-GB'?'File not found on this phone':'ফাইলটি ফোনে পাওয়া যায়নি');return}x.blob=await r.blob()}
      return x;
    }
    if(op==='delete'){const x=await find();if(x?.media)Android.deleteMedia(x.media)}
    return raw(mode,action);
  };
};
// Adds share popup downloads to the Files page.
window.__files=async()=>{
  if(document.readyState!=='complete')return;
  try{
    const list=JSON.parse(Android.sharedFiles());
    if(!list.length)return;
    await openTriDB();
    for(const f of list){await dbRequest('readwrite',s=>s.put({...f,id:'share-'+f.media,createdAt:Date.now()}));Android.sharedDone(f.media)}
    window.renderFiles?.();
  }catch(e){console.warn(e)}
};
// Network choice on the Settings page.
const networkSetting=()=>{
  const page=document.querySelector('#settings');if(!page)return;
  const en=appLoc==='en-GB',label=document.createElement('label'),select=document.createElement('select');
  label.style.cssText='display:block;margin:16px 0';
  label.textContent=en?'Download using':'ডাউনলোড হবে';
  select.style.cssText='display:block;width:100%;margin-top:6px';
  select.add(new Option(en?'Wi-Fi only':'শুধু Wi-Fi','1'));
  select.add(new Option(en?'Wi-Fi or mobile data':'Wi-Fi অথবা মোবাইল ডেটা','0'));
  const show=()=>select.value=Android.getWifiOnly()?'1':'0';
  select.onchange=()=>Android.setWifiOnly(select.value==='1');
  show();addEventListener('focus',show);
  label.append(select);page.append(label);
  // Off by default: shared Facebook and Instagram links download straight away.
  const askLabel=document.createElement('label'),box=document.createElement('input');
  askLabel.style.cssText='display:flex;gap:8px;align-items:center;margin:16px 0';
  box.type='checkbox';box.checked=Android.getAskOther();
  box.onchange=()=>Android.setAskOther(box.checked);
  askLabel.append(box,en?'Ask quality for Facebook and Instagram':'Facebook ও Instagram-এ কোয়ালিটি জিজ্ঞেস করো');
  page.append(askLabel);
};
addEventListener('load',()=>{linkFiles();window.__files();networkSetting()});
// The app already saves every download to Download/TriSave.
const click=HTMLAnchorElement.prototype.click;
HTMLAnchorElement.prototype.click=function(){if(this.download&&this.href.startsWith('blob:'))return toast(appLoc==='en-GB'?'Saved in Download/TriSave':'Download/TriSave ফোল্ডারে আছে');click.call(this)};
if(navigator.serviceWorker)navigator.serviceWorker.register=()=>new Promise(()=>{});
})();
