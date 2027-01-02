package dev.pocketcode.studio;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Small changes to OpenCode's bundled JS, applied while the engine is unpacked, so a turn can go on exactly where it
 * stopped without a new message:
 * <ul>
 * <li>POCKET_RESUME=1 (or since:&lt;ms&gt; = only when the session's last user message is that recent) runs the model
 * again on the session as it is, reusing the last user message instead of adding one;</li>
 * <li>an empty model reply is asked again with the same request after a pause (3, 8, 20, 45, 90 s) instead of
 * OpenCode's "no visible output, continue" message.</li>
 * </ul>
 * A patch whose text is not found (another OpenCode build) is skipped; the engine then works as before.
 */
final class EnginePatch {
    /** Part of the engine folder name: bump when the patches change so phones unpack the engine again. */
    static final int VERSION = 1;
    private static final String[][] PATCHES = {
            {"chunk-vj7f2pw7.js", "if(Ye.resume!==!1)yield*d.poke(qe)", "if(Ye.resume!==!1)yield*(Ye.metadata?.pocketResume===!0?d.resume(qe).pipe(Je,It(A,{startImmediately:!0}),xe):d.poke(qe))"},
            {"chunk-191w6jrb.js", "let g=wt.create(),m=K(e),", "let g=wt.create(),__rs=await __pocketResumeIDs(e),m=K(e),"},
            {"chunk-191w6jrb.js", "o.admission=e.client.session.prompt({sessionID:e.sessionID,id:g,text:e.message,files:e.files,delivery:\"steer\"})", "o.admission=e.client.session.prompt({sessionID:e.sessionID,id:__rs?__rs.user:g,text:e.message,files:e.files,delivery:\"steer\",...__rs?{metadata:{pocketResume:!0}}:{}})"},
            {"chunk-191w6jrb.js", "let N=await Y(e.client,e.sessionID,g);", "let N=await Y(e.client,e.sessionID,__rs?__rs.last:g);"},
            {"chunk-191w6jrb.js", "let i=(await o.admission?.catch(()=>{return}))?.time.created;", "let i=__rs?__rs.at:(await o.admission?.catch(()=>{return}))?.time.created;"},
            {"chunk-r6ghh0v0.js", "let un=(yield*d.context(Xe)).filter((pn)=>pn.type===\"user\"||pn.type===\"assistant\").slice(-3);if(un.length===3&&un.every((pn)=>pn.type===\"assistant\"&&pn.finish===\"stop\"&&!hz(pn)))return yield*new eB({error:{type:\"empty-response\",message:\"Response remained empty after two continuations\"}});yield*e.publish(Dg,{sessionID:Xe,text:gz}),kt=wt.create()})", "let __w=[3,8,20,45,90],__m=globalThis.__pocketEmpty??=new Map,__n=__m.get(Xe)??0;if(__n>=__w.length){__m.delete(Xe);return yield*new eB({error:{type:\"empty-response\",message:\"Response remained empty after retries\"}})}__m.set(Xe,__n+1),yield*pt.wait({decision:{attempt:__n+1,delay:(process.env.POCKET_EMPTY_SCALE?1:1e3)*__w[__n]},error:{type:\"empty-response\",message:\"Empty reply\"},assistantMessageID:kt}),kt=wt.create()})"},
            {"chunk-r6ghh0v0.js", "Completed:s(function*(un){if(!un.needsContinuation)", "Completed:s(function*(un){globalThis.__pocketEmpty?.delete(Xe);if(!un.needsContinuation)"}
    };
    /** Appended to the CLI run chunk: the ids a resumed run reuses. */
    private static final String RESUME_JS = "\nasync function __pocketResumeIDs(e){let m=process.env.POCKET_RESUME;if(!m)return null;try{let u=(await e.client.message.list({sessionID:e.sessionID,limit:1,order:\"desc\",type:\"user\"}))?.data?.[0],l=(await e.client.message.list({sessionID:e.sessionID,limit:1,order:\"desc\"}))?.data?.[0];if(!u||!l)return null;if(m.startsWith(\"since:\")&&!((u.time?.created??0)>=Number(m.slice(6))-5000))return null;return{user:u.id,last:l.id,at:Date.now()}}catch{return null}}\n";
    static final String RUN_CHUNK = "chunk-191w6jrb.js";
    private EnginePatch() {}
    static boolean touches(String name) {
        for (String[] p : PATCHES)
            if (p[0].equals(name))
                return true;
        return false;
    }
    /** The file with every patch for it applied; patches that don't match exactly once are left out. */
    static byte[] apply(String name, byte[] data, Map<String, Integer> applied) {
        String s = new String(data, StandardCharsets.UTF_8);
        boolean resume = false;
        for (String[] p : PATCHES) {
            if (!p[0].equals(name))
                continue;
            int at = s.indexOf(p[1]);
            if (at < 0 || s.indexOf(p[1], at + 1) >= 0)
                continue;
            s = s.substring(0, at) + p[2] + s.substring(at + p[1].length());
            applied.merge(name, 1, Integer::sum);
            if (p[2].contains("__pocketResumeIDs"))
                resume = true;
        }
        if (resume)
            s += RESUME_JS;
        return s.getBytes(StandardCharsets.UTF_8);
    }
    static int count() {
        return PATCHES.length;
    }
}
