package org.navkit.bgeo;

import android.content.SharedPreferences;
import android.os.Looper;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;

/** Tests independent mine switches, the verified render binding, and native event delivery. */
public final class BaiduMineCardsTest {
    private static int checks;
    private static final String[] FUNC_KEYS={Spec.K_MINE_GRID,Spec.K_MINE_CAR,Spec.K_MINE_VOICE,
        Spec.K_MINE_CARNAV,Spec.K_MINE_SPORT,Spec.K_MINE_BUILD};
    private static final String[][] FUNC_CARDS={{"common"},{"car"},{"voice","oldVoice"},{"carLogo"},
        {"sport"},{"contribution","ugc"}};
    private static final List<String> ALWAYS_HIDDEN=Arrays.asList(
        "goldCoin","dxmFinance","userOperation","digitalAssets","shop","gold","banner","sign");
    private static void check(boolean ok,String label){checks++;if(!ok)throw new AssertionError(label);}
    private static void set(String name,Object value)throws Exception{
        Field f=Cfg.class.getDeclaredField(name);f.setAccessible(true);f.set(null,value);
    }
    public static final class RuntimeContext {
        public String event,payload;
        public void o(String name,Object value){event=name;payload=(String)value;}
    }
    public static final class Runtime {
        public final RuntimeContext context=new RuntimeContext();
        public RuntimeContext getTalosRuntimeContext(){return context;}
    }
    public static void main(String[] args)throws Exception{
        if(Looper.getMainLooper()==null)Looper.prepareMainLooper();
        Class<?> threadClass=Class.forName("android.app.ActivityThread");
        threadClass.getMethod("systemMain").invoke(null);
        Map<String,Object> values=new HashMap<>();
        SharedPreferences prefs=(SharedPreferences)Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(),
            new Class<?>[]{SharedPreferences.class},(p,m,a)->{
                if(m.getName().equals("getAll"))return new HashMap<>(values);
                if(m.getName().equals("edit"))return Proxy.newProxyInstance(SharedPreferences.Editor.class.getClassLoader(),
                    new Class<?>[]{SharedPreferences.Editor.class},(editor,edit,pending)->{
                        if(edit.getName().startsWith("put")){values.put((String)pending[0],pending[1]);return editor;}
                        if(edit.getName().equals("commit"))return true;
                        return editor;
                    });
                if(m.getName().startsWith("get"))return values.containsKey(a[0])?values.get(a[0]):a[1];
                return null;
            });
        set("localCache",prefs);set("resolved",prefs);set("embState",1);set("backendState",Cfg.BACKEND_LOCAL);
        for(int mask=0;mask<64;mask++){
            values.put(Spec.K_MINE_APPLY,true);
            values.put(Spec.K_MINE_OPS,true);
            values.put(Spec.K_MINE_AD,true);
            values.put(Spec.K_MINE_SIGN,true);
            List<String> expected=new ArrayList<>(ALWAYS_HIDDEN);
            for(int bit=0;bit<6;bit++){
                boolean visible=(mask&(1<<bit))!=0;values.put(FUNC_KEYS[bit],visible);
                if(!visible)expected.addAll(Arrays.asList(FUNC_CARDS[bit]));
            }
            set("expires",0L);
            check(BaiduMineCards.hidden().equals(expected),"independent functional combination "+mask);
            values.put(Spec.K_MINE_APPLY,false);set("expires",0L);
            check(BaiduMineCards.hidden().equals(ALWAYS_HIDDEN),"master off restores functional cards while keeping pure ads hidden "+mask);
        }
        String plain="var page={initData:function(){return{cardList:[].concat(base)}},"+
            "created:function(){this.nativeCreated=1},attached:function(){},detached:function(){this.nativeDetached=1},"+
            "processServerData:function(e){this.processCardList(e.data)},"+
            "processCardList:function(e){this.data.set(\"cardList\",[].concat(e))}};"+
            "var template='s-for=\"cardName in cardList\"';";
        String showCardListTrackBy=plain.replace("s-for=\"cardName in cardList\"",
            "s-for=\"cardName in showCardList trackBy cardName\"");
        String compiled=plain.replace("s-for=\"cardName in cardList\"",
            "for:{item:\"cardName\",value:{type:4,paths:[{type:1,value:\"cardList\"}]}}");
        String compiledShow=plain.replace("s-for=\"cardName in cardList\"",
            "for:{item:\"cardName\",value:{type:4,paths:[{type:1,value:\"showCardList\"}]}}");
        List<String> hidden=Arrays.asList("car","voice");
        for(String source:Arrays.asList(plain,showCardListTrackBy,compiled,compiledShow)){
            String adapted=BaiduMineCards.script(source,hidden);
            check(!adapted.equals(source),"known template adapted");
            check(adapted.contains("this.data.set(\"cardList\",[].concat(e))"),"native model assignment preserved");
            check(adapted.contains("nativeCreated=1")&&adapted.contains("nativeDetached=1"),"native lifecycle preserved");
            check(adapted.contains("__nkMineCards237"),"separate render array");
            check(!adapted.contains("Array.prototype")&&!adapted.contains("gk"),"no global mutations");
            check(BaiduMineCards.script(adapted,hidden).equals(adapted),"idempotent");
            check(!BaiduMineCards.script(source,Collections.emptyList()).equals(source),"all-on still subscribes");
            check(BaiduMineCards.script(source+source,hidden).equals(source+source),"ambiguous shape unchanged");
        }
        check(BaiduMineCards.script("unrelated",hidden).equals("unrelated"),"unknown script unchanged");
        String userCoreSign = plain + "<tag isShowNewSignBtn=\"{{phoneInfo.gk !== '0' && isCarPlay !== 1}}\"/>";
        String userCoreAdapted = BaiduMineCards.script(userCoreSign, Arrays.asList("sign"));
        check(userCoreAdapted.contains("isShowNewSignBtn=\"{{__nkMineSign238 && phoneInfo.gk !== '0' && isCarPlay !== 1}}\""), "userCore sign template rewritten");
        String userCenterSign = compiled + "{name:\"isShowNewSignBtn\",expr:{type:8,operator:76,segs:[{type:8,operator:155,segs:[{type:4,paths:[{type:1,value:\"phoneInfo\"},{type:1,value:\"gk\"}]},{type:1,value:\"0\"}]},{type:8,operator:155,segs:[{type:4,paths:[{type:1,value:\"isCarPlay\"}]},{type:2,value:1}]}]}}";
        String userCenterAdapted = BaiduMineCards.script(userCenterSign, Arrays.asList("sign"));
        check(userCenterAdapted.contains("paths:[{type:1,value:\"__nkMineSign238\"}]"), "userCenter sign AST rewritten");
        for(String key:FUNC_KEYS){
            values.put(Spec.K_MINE_APPLY,false);
            check(App.write(key,false),"child off commits through actual embedded settings path");
            check(Boolean.TRUE.equals(values.get(Spec.K_MINE_APPLY)),"disabling individual card enables master");
            values.put(Spec.K_MINE_APPLY,false);
            check(App.write(key,true),"child on commits through actual embedded settings path");
            check(Boolean.TRUE.equals(values.get(Spec.K_MINE_APPLY)),"enabling individual card enables master");
        }
        // Non-embedded mode with service == null must return false instead of writing local prefs.
        set("embState",0);
        Field svcField=App.class.getDeclaredField("service");svcField.setAccessible(true);
        Field hostEmb=org.navkit.geoassist.HostInfo.class.getDeclaredField("embedded");hostEmb.setAccessible(true);
        Object prevSvc=svcField.get(null);
        Object previousHostMode=hostEmb.get(null);
        try {
            svcField.set(null,null);
            // The embedded build defaults to local preferences when host evidence is absent.
            // Set the host verdict explicitly to exercise the standalone write path in both builds.
            hostEmb.set(null,Boolean.FALSE);
            values.put("test_non_emb_key",true);
            check(!App.write("test_non_emb_key",false),"non-embedded write with null service returns false");
            check(Boolean.TRUE.equals(values.get("test_non_emb_key")),"non-embedded null service does not mutate local prefs");
        } finally {
            hostEmb.set(null,previousHostMode);
            svcField.set(null,prevSvc);
            set("embState",1);
        }
        Runtime runtime=new Runtime();BaiduMineCards.track(runtime);
        Method publish=BaiduMineCards.Companion.getClass().getDeclaredMethod("publish");publish.setAccessible(true);
        values.put(Spec.K_MINE_APPLY,true);
        for(String key:FUNC_KEYS)values.put(key,false);
        values.put(Spec.K_MINE_GRID,true);set("expires",0L);publish.invoke(BaiduMineCards.Companion);
        check(BaiduMineCards.EVENT.equals(runtime.context.event),"verified native emitter event");
        check(!runtime.context.payload.contains("common")&&runtime.context.payload.contains("carLogo")&&runtime.context.payload.contains("sign"),"only grid on; pure ads always hidden");
        values.put(Spec.K_MINE_APPLY,false);set("expires",0L);publish.invoke(BaiduMineCards.Companion);
        check(!runtime.context.payload.contains("carLogo")&&runtime.context.payload.contains("goldCoin")&&runtime.context.payload.contains("sign"),"master-off restores functional cards only");
        if(args.length==3){
            String source=new String(Files.readAllBytes(Paths.get(args[0])),StandardCharsets.UTF_8);
            String adapted=BaiduMineCards.script(source,hidden);
            check(!adapted.equals(source),"actual device bundle adapted "+args[1]);
            Files.write(Paths.get(args[2]),adapted.getBytes(StandardCharsets.UTF_8));
        }
        System.out.println("PASS BaiduMineCardsTest "+checks+" assertions");
    }
}
