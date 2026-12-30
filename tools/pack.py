"""Repackage the locally installed Android/Bionic OpenCode CLI for a private APK."""
import os, re, shutil, struct, zipfile, subprocess, hashlib, json
from pathlib import Path
prefix = Path(os.environ["PREFIX"])
oc = prefix / 'lib/opencode'
build = Path('build')
assets = build / 'assets'
libs = build / 'lib/arm64-v8a'
for d in [assets, libs]:
    if d.exists(): shutil.rmtree(d)
    d.mkdir(parents=True)
versions = {}
for pkg in ['opencode','bun','libicu','libc++','pcre2','ripgrep']:
    versions[pkg] = subprocess.check_output(['dpkg-query','-W','-f=${Version}',pkg],text=True)
if not versions['opencode'].startswith('2.6.6'):
    raise SystemExit('Recheck CLI compatibility before updating from OpenCode 2.6.6')
print(versions)
(assets/'versions.json').write_text(json.dumps(versions,indent=2))
notices=assets/'licenses'
shutil.copytree('licenses',notices)
for name in ['bun','pcre2','opencode','ripgrep']:
    shutil.copyfile(prefix/f'share/doc/{name}/copyright',notices/(name+'.txt'))
shutil.copyfile(prefix/'share/LICENSES/Unlicense.txt',notices/'ripgrep-unlicense.txt')

# Android's package manager extracts only lib*.so into nativeLibraryDir.
# Replace ICU's versioned ELF names in place, preserving string table offsets.
icu = {f'libicu{x}.so.79':f'libicu{x}79.so' for x in ('data','uc','i18n')}
native = {'bin/bun':'libbun.so','bin/rg':'librg.so','lib/libc++_shared.so':'libc++_shared.so',
          'lib/libpcre2-8.so':'libpcre2-8.so', **{'lib/'+k:v for k,v in icu.items()}}
native[str(next(oc.glob('opencode-pty-*')).relative_to(prefix))]='libocpty.so'
for src,dest in native.items():
    data = (prefix/src).read_bytes()
    if data[:4] != b'\x7fELF' or struct.unpack_from('<H',data,18)[0] != 183:
        raise ValueError(f'{src} must be an arm64 Android binary')
    for old,new in {**icu,str(prefix/'lib'):'$ORIGIN'}.items():
        data=data.replace(old.encode()+b'\0',new.encode().ljust(len(old)+1,b'\0'))
    path = libs/dest
    path.write_bytes(data)
    path.chmod(0o755)
for name in native.values():
    elf=subprocess.check_output(['readelf','-d',str(libs/name)],text=True)
    for dep in re.findall(r'NEEDED.*?\[(.*?)\]',elf):
        assert dep in native.values() or dep in ['libc.so','libdl.so','libm.so','liblog.so'],dep
    assert str(prefix) not in elf

# The command-line entrypoint never renders a TUI or serves the desktop web UI.
def once(s,old,new):
    assert s.count(old)==1,old
    return s.replace(old,new)

# Appended to the patched run chunk: the shared stdin router and the steering bridge (see the chunk patch below).
POCKET_STEER_JS="""
function __pocketIO(){let io=globalThis.__pocketIOState;if(io)return io;
io=globalThis.__pocketIOState={buf:[],waiters:[],queued:[],done:!1,onPrompt:null,
next(){if(io.buf.length)return Promise.resolve({done:!1,value:io.buf.shift()});if(io.done)return Promise.resolve({done:!0,value:void 0});return new Promise((r)=>io.waiters.push(r))}};
let rl=__pocketCI({input:process.stdin,terminal:!1});io.rl=rl;
rl.on("line",(line)=>{let msg=null;try{msg=JSON.parse(line)}catch{}
if(msg&&msg.type==="prompt"&&typeof msg.text==="string"){if(io.onPrompt)io.onPrompt(msg);else io.queued.push(msg);return}
let w=io.waiters.shift();if(w)w({done:!1,value:line});else io.buf.push(line)});
rl.on("close",()=>{io.done=!0;for(let w of io.waiters.splice(0))w({done:!0,value:void 0})});return io}
function __pocketSteerOut(o){process.stdout.write(JSON.stringify({type:"steer",...o})+"\\n")}
function __pocketSteerStart(e){if(process.env.POCKET_INTERACTIVE!=="1")return;
let io=__pocketIO(),st=globalThis.__pocketSteer={pending:new Set,byInbox:new Map,seq:0,closed:!1};
io.onPrompt=(msg)=>{let cid=String(msg.id??"");
if(st.closed||!msg.text.trim()){__pocketSteerOut({id:cid,status:"failed",error:st.closed?"finished":"empty"});return}
let id=wt.create();st.seq++;
let p=e.client.session.prompt({sessionID:e.sessionID,id,text:msg.text,delivery:"steer"}).then(()=>{st.byInbox.set(id,cid);st.seq++;__pocketSteerOut({id:cid,status:"accepted"})},(err)=>__pocketSteerOut({id:cid,status:"failed",error:String(err?.message??err)})).finally(()=>st.pending.delete(p));
st.pending.add(p)};
for(let m of io.queued.splice(0))io.onPrompt(m)}
"""

# Bundle the JS, syntax data and WASM, without foreign platforms or user state.
root=str(oc)+'/'
with zipfile.ZipFile(assets/'engine.zip','w',zipfile.ZIP_DEFLATED,compresslevel=5) as z:
    # Match the models endpoint and query used by this OpenCode version.
    models=build/'models.json'
    if not models.is_file():
        endpoint='https://models.opencode.ai/experimental/v2.0/api.json?type=chat,decision,image,video,realtime,embedding,transcription,speech&include=openai-codex,openai-chatgpt'
        subprocess.run(['curl','-fsSL','--retry','2','--compressed',endpoint,'-o',str(models)+'.part'],check=True)
        Path(str(models)+'.part').replace(models)
    catalog=json.loads(models.read_bytes())
    assert 'opencode' in catalog and 'opencode-go' in catalog
    z.write(models,'models.json')
    for f in sorted(oc.iterdir()):
        if f.suffix not in ['.js','.wasm','.scm','.toml']: continue
        data=f.read_bytes()
        if f.suffix=='.js':
            s=data.decode().replace('#!'+str(prefix)+'/bin/env bun','#!/system/bin/env bun')
            s=re.sub('"'+re.escape(root)+r'([\w.-]+\.js)"',r'"./\1"',s)
            s=s.replace('"'+root,'import.meta.dir+"/')
            # OpenCode relaunches itself for the private, authenticated stdio service.
            if 'function wG(){let e=s.basename(process.execPath' in s:
                s=s.replace('e!=="bun"&&e!=="node"', 'e!=="libbun"&&e!=="bun"&&e!=="node"')
                s=s.replace('return[process.execPath,o]', 'return[process.execPath,"--smol","--no-install","--no-env-file","--config="+import.meta.dir+"/bunfig.toml",o]')
            # Interactive Android host answers OpenCode permission.asked events over the CLI pipes.
            if f.name=='chunk-191w6jrb.js':
                begin=s.index('y=async(i)=>{let d=e.auto&&i.metadata')
                end=s.index(',b=(i,d)=>i.sessionID',begin)
                fallback=s[begin+len("y=async(i)=>{"):end-1]
                bridge="""y=async(i)=>{
                    if(process.env.POCKET_INTERACTIVE!=="1"){FALLBACK;return}
                    let answer="reject";
                    try {
                        let lines=__pocketIO();
                        console.log(JSON.stringify({type:"permission",requestID:i.id,action:i.action,resources:i.resources,metadata:i.metadata}));
                        let item=await lines.next();
                        if(!item.done){
                            let reply=JSON.parse(item.value);
                            if(reply.requestID===i.id && reply.once===true)answer="once";
                        }
                    }catch{}
                    await e.client.permission.reply({sessionID:i.sessionID,requestID:i.id,decision:answer});
                }"""
                s=s[:begin]+bridge.replace("FALLBACK",fallback)+s[end:]
                # Forms (OpenCode question tool, web search provider choice, …): the CLI cancels forms it "cannot
                # answer" and marks the run failed. The interactive host answers them instead.
                fbegin=s.index('t=async(i)=>{let d=i.metadata?.kind==="question";')
                fend=s.index(',s=async()=>{while(!0)',fbegin)
                fbody=s[fbegin+len("t=async(i)=>{"):fend-1]
                fbridge="""t=async(i)=>{
                    if(process.env.POCKET_INTERACTIVE!=="1"){FALLBACK;return}
                    let h=i.sessionID==="global"?[{headers:{"x-opencode-directory":encodeURIComponent(e.location.directory)}}]:[];
                    let answer=null;
                    try {
                        let full=await e.client.session.form.get({sessionID:i.sessionID,formID:i.id},...h).catch(()=>null);
                        let lines=__pocketIO();
                        console.log(JSON.stringify({type:"form",formID:i.id,sessionID:i.sessionID,title:(full&&full.title)||i.title,metadata:(full&&full.metadata)||i.metadata,fields:(full&&full.fields)||i.fields||[]}));
                        let item=await lines.next();
                        if(!item.done){
                            let reply=JSON.parse(item.value);
                            if(reply.formID===i.id && reply.answer && typeof reply.answer==="object")answer=reply.answer;
                        }
                    }catch{}
                    if(answer){await e.client.session.form.reply({sessionID:i.sessionID,formID:i.id,answer},...h).catch((n)=>{if(!V(n))throw n});return}
                    await e.client.session.form.cancel({sessionID:i.sessionID,formID:i.id,message:"The user skipped this question. Continue without it."},...h).catch((n)=>{if(!V(n))throw n});
                }"""
                s=s[:fbegin]+fbridge.replace("FALLBACK",fbody)+s[fend:]
                # Steering: one stdin reader routes every line. {"type":"prompt","id","text"} lines go straight into the
                # running session as a user message with OpenCode's own delivery:"steer" (delivered before the agent's
                # next model call, even mid-work); every other line answers the pending permission/form. Each prompt is
                # acknowledged with {"type":"steer","id","status":"accepted"|"failed"}. The run only finishes once no
                # accepted prompt is still waiting in the session inbox and the session is idle.
                s=once(s,'async function j(e){let a=new AbortController', 'async function j(e){if(process.env.POCKET_INTERACTIVE==="1")__pocketIO();let a=new AbortController')
                s=once(s,'await o.admission;let[i,d,n]=', 'await o.admission;__pocketSteerStart(e);let[i,d,n]=')
                s=once(s,'let E=o.failure?void 0:await r();if(!E)return{...N,background:l};',
                    'let __q=globalThis.__pocketSteer?.seq,E=o.failure?void 0:await r();if(!E){let st=globalThis.__pocketSteer;'
                    'if(st&&!o.failure&&st.pending.size){await Promise.allSettled([...st.pending]);continue}'
                    'if(st&&!o.failure&&st.seq!==__q)continue;'
                    'if(st){st.closed=!0;if(st.seq>0)l=!0;if(o.failure&&st.byInbox.size)for(let it of await e.client.session.inbox.list({sessionID:e.sessionID}).catch(()=>[])){'
                    'let x=st.byInbox.get(it.id);if(x===void 0)continue;await e.client.session.inbox.cancel({sessionID:e.sessionID,inboxID:it.id}).catch(()=>{});'
                    '__pocketSteerOut({id:x,status:"failed",error:"run failed"})}}'
                    'return{...N,background:l}}')
                s=once(s,'finally{a.abort(),c.return?.(void 0).catch(()=>{}),await w()}',
                    'finally{if(globalThis.__pocketSteer)globalThis.__pocketSteer.closed=!0;globalThis.__pocketIOState?.rl?.close();a.abort(),c.return?.(void 0).catch(()=>{}),await w()}')
                s=once(s,'// @bun\n','// @bun\nimport{createInterface as __pocketCI}from"node:readline";\n')
                s+=POCKET_STEER_JS
                assert 'm=process.stdin.isTTY?void 0:g?' in s
                s=s.replace('m=process.stdin.isTTY?void 0:g?', 'm=process.env.POCKET_INTERACTIVE==="1"||process.stdin.isTTY?void 0:g?')
            assert str(prefix) not in s, f
            data=s.encode()
        z.writestr(f.name,data)
(assets/'revision.txt').write_text(hashlib.sha256((assets/'engine.zip').read_bytes()).hexdigest()[:16])
print('Android runtime prepared')
