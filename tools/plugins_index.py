import json,re,urllib.request,concurrent.futures as cf
def get(u,t=30):
    r=urllib.request.Request(u,headers={"User-Agent":"Owlbit"})
    return urllib.request.urlopen(r,timeout=t).read().decode()
M="anthropics/claude-plugins-official"
mk=json.loads(get(f"https://cdn.jsdelivr.net/gh/{M}@main/.claude-plugin/marketplace.json"))
lists={}
def listing(repo,ref):
    key=(repo,ref)
    if key in lists: return lists[key]
    for r in ([ref] if ref else [])+["main","master"]:
        try:
            d=json.loads(get(f"https://data.jsdelivr.com/v1/packages/gh/{repo}@{r}?structure=flat"))
            lists[key]=(r,[f["name"] for f in d["files"]]); return lists[key]
        except Exception: pass
    lists[key]=None; return None
def resolve(x):
    s=x["source"]
    if isinstance(s,str): return M,"main",s.lstrip("./").rstrip("/")
    url=s.get("url",s.get("repo",""))
    m=re.search(r"github\.com[/:]([^/]+/[^/.]+)",url)
    repo=m.group(1) if m else (url if re.match(r"^[^/]+/[^/]+$",url) else None)
    if not repo: return None
    return repo, s.get("sha",s.get("ref","")), s.get("path","").lstrip("./").rstrip("/")
def work(x):
    r=resolve(x)
    if not r: return x["name"],None
    repo,ref,path=r
    l=listing(repo,ref)
    if not l: return x["name"],None
    ref2,files=l
    base="/"+path+"/" if path else "/"
    sk=cm=0; mcp=None; pj=None
    for f in files:
        if not f.startswith(base): continue
        rel=f[len(base):]
        if re.fullmatch(r"(?i)skills/[^/]+/SKILL\.md",rel): sk+=1
        elif re.fullmatch(r"(?i)commands/[^/]+\.md",rel): cm+=1
        elif rel==".mcp.json": mcp=f
        elif rel==".claude-plugin/plugin.json": pj=f
    remote=local=0
    servers={}
    try:
        if mcp:
            m=json.loads(get(f"https://cdn.jsdelivr.net/gh/{repo}@{ref2}{mcp}")); servers.update(m.get("mcpServers",m))
        if pj:
            p=json.loads(get(f"https://cdn.jsdelivr.net/gh/{repo}@{ref2}{pj}"))
            if isinstance(p.get("mcpServers"),dict): servers.update(p["mcpServers"])
    except Exception: pass
    for k,v in servers.items():
        if isinstance(v,dict) and v.get("url"): remote+=1
        elif isinstance(v,dict): local+=1
    return x["name"],{"skills":sk,"commands":cm,"mcp":remote,"local":local}
# prefetch listings per repo serially-ish to dedupe
with cf.ThreadPoolExecutor(12) as ex:
    res=dict(ex.map(work,mk["plugins"]))
out={k:v for k,v in res.items() if v and (v["skills"] or v["commands"] or v["mcp"])}
print(len(mk["plugins"]),"total",len(out),"usable", sum(1 for v in res.values() if v is None),"unreadable")
json.dump({"generated":"2026-12-30","source":M,"plugins":out},open("plugins-usable.json","w"),indent=0)
