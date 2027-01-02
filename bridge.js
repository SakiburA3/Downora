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
  return new Response(Android.status(id));
};
// The app already saves every download to Download/TriSave.
const click=HTMLAnchorElement.prototype.click;
HTMLAnchorElement.prototype.click=function(){if(this.download&&this.href.startsWith('blob:'))return toast('Download/TriSave ফোল্ডারে আছে');click.call(this)};
if(navigator.serviceWorker)navigator.serviceWorker.register=()=>new Promise(()=>{});
})();
