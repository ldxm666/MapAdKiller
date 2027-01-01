package org.navkit.bgeo;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Looper;
import android.view.View;
import java.lang.ref.WeakReference;
import java.lang.reflect.*;
import java.util.*;

/** TEST-CFG-BAIDU-234: remote callbacks and embedded invalidation refresh the same native consumers. */
public final class BaiduConfigRefreshTest {
    private static int checks;
    private static void check(boolean ok,String label){checks++;if(!ok)throw new AssertionError(label);}
    private static void set(Class<?> cls,String name,Object value)throws Exception{Field f=cls.getDeclaredField(name);f.setAccessible(true);f.set(null,value);}
    public static final class Tools { public int binds;public void updateView(){binds++;} }
    public static final class VoiceBar extends View {
        public int closes;
        public VoiceBar(Context c) { super(c); }
        public void closePopupWindow() { closes++; }
    }
    public static void main(String[] ignored)throws Exception{
        if(Looper.getMainLooper()==null)Looper.prepareMainLooper();
        Class<?> at=Class.forName("android.app.ActivityThread");
        Context c=(Context)at.getMethod("getSystemContext").invoke(at.getMethod("systemMain").invoke(null));
        Map<String,Object> values=new HashMap<>();
        SharedPreferences prefs=(SharedPreferences)Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(),new Class[]{SharedPreferences.class},(p,m,a)->{
            if(m.getName().equals("getAll"))return new HashMap<>(values);
            if(m.getName().equals("contains"))return values.containsKey(a[0]);
            if(m.getName().startsWith("get"))return values.getOrDefault(a[0],a[1]);return null;
        });
        set(Cfg.class,"localCache",prefs);set(Cfg.class,"resolved",prefs);set(Cfg.class,"embState",1);
        Field lf=Cfg.class.getDeclaredField("listener");lf.setAccessible(true);
        SharedPreferences.OnSharedPreferenceChangeListener listener=(SharedPreferences.OnSharedPreferenceChangeListener)lf.get(null);
        values.put(Spec.K_HC,true);values.put(Spec.K_HC_HOME,true);values.put(Spec.K_HC_COMPANY,true);values.put(Spec.K_HC_SETTING,true);
        Cfg.invalidate();
        BaiduCommuteTest.NativeCommute commute=new BaiduCommuteTest.NativeCommute(c);BaiduCommute.apply(commute);
        Tools tools=new Tools();set(BaiduToolGrid.class,"component",new WeakReference<Object>(tools));
        set(BaiduToolGrid.class,"updateView",Tools.class.getMethod("updateView"));
        for(int i=0;i<12;i++){
            boolean show=i%2==0;int before=commute.binds,tbefore=tools.binds;
            values.put(Spec.K_HC_HOME,show);listener.onSharedPreferenceChanged(prefs,Spec.K_HC_HOME);
            check(commute.binds==before+1,"remote preference callback rebinds commute");
            check(commute.homeInfo.getVisibility()==(show?View.VISIBLE:View.GONE),"remote Home switch applies without settings UI");
            check(commute.companyInfo.getVisibility()==View.VISIBLE,"Company independent of Home");
            check(tools.binds==tbefore,"commute callback leaves tools alone");
            values.put(Spec.K_HC_HOME,!show);Cfg.invalidate(Spec.K_HC_HOME);
            check(commute.homeInfo.getVisibility()==(!show?View.VISIBLE:View.GONE),"embedded invalidation has same result");
            before=commute.binds;listener.onSharedPreferenceChanged(prefs,Spec.K_TOOL+"test");
            check(tools.binds==tbefore+1&&commute.binds==before,"tool callback refreshes only native tools");
        }
        int cb=commute.binds,tb=tools.binds;listener.onSharedPreferenceChanged(prefs,"unrelated");
        check(commute.binds==cb&&tools.binds==tb,"unrelated writes do not reconstruct native UI");
        listener.onSharedPreferenceChanged(prefs,null);
        check(commute.binds==cb+1&&tools.binds==tb+1,"bulk remote change refreshes both consumers");
        cb=commute.binds;tb=tools.binds;Cfg.invalidate();
        check(commute.binds==cb+1&&tools.binds==tb+1,"bulk local restore refreshes both consumers");
        values.put(Spec.K_TOOLS,true);
        values.put(Spec.K_TOOL+"IP广场",false);
        values.put(Spec.K_TOOL+"骑行",false);
        values.put(Spec.K_TOOL+"骑行路线",true);
        Cfg.invalidate();
        check(!BaiduHooks.toolVisible("IP广场")&&!BaiduHooks.toolItemVisible(" ＩＰ广场 "),"home and More use the same IP plaza switch");
        check(!BaiduHooks.toolVisible("骑行")&&BaiduHooks.toolItemVisible("骑行路线"),"exact tool labels do not share the short-name preference");
        values.put(Spec.K_TOOL+"IP广场",true);Cfg.invalidate();
        check(BaiduHooks.toolItemVisible("IP 广场"),"IP plaza can be restored through its switch");
        check(Arrays.asList(Spec.toolLabels()).containsAll(Arrays.asList("骑手地图","看新车","皮肤")),"observed directory entries have switches");
        // Unset TOOLS_DEFAULT_OFF keys must default hidden (regression for 1-arg Cfg.visible bug)
        values.remove(Spec.K_TOOL+"旅游");
        values.remove(Spec.K_TOOL+"美食团购");
        values.remove(Spec.K_TOOL+"订单");
        values.remove(Spec.K_TOOL+"足迹");
        values.remove(Spec.K_TOOL+"全民共建");
        values.remove(Spec.K_TOOL+"IP广场");
        Cfg.invalidate();
        check(!BaiduHooks.toolItemVisible("旅游")&&!BaiduHooks.toolItemVisible("美食团购")&&!BaiduHooks.toolItemVisible("订单"),"unset TOOLS_DEFAULT_OFF items stay hidden in More");
        check(!BaiduHooks.toolItemVisible("足迹")&&!BaiduHooks.toolItemVisible("全民共建"),"unset default-off More items stay hidden");
        check(BaiduHooks.toolItemVisible("IP广场"),"unset default-on tool remains visible");
        check(!Spec.defaultVisible(Spec.K_MINE_SKIN_PROMOTION),"mine_skin_promotion defaults false");
        BaiduSearchEntries entries=BaiduSearchEntries.INSTANCE;
        android.widget.LinearLayout header=new android.widget.LinearLayout(c);
        View categories=new View(c), addresses=new View(c);
        header.addView(categories);header.addView(addresses);
        VoiceBar voice=new VoiceBar(c);
        entries.bindCategories(categories);
        check(categories.getVisibility()==View.VISIBLE && entries.showVoice(voice),"search entries default visible");
        values.put(Spec.K_SEARCH_CHIPS,false);Cfg.invalidate(Spec.K_SEARCH_CHIPS);
        check(categories.getVisibility()==View.VISIBLE && entries.showVoice(voice),"home chips independent of search");
        values.put(Spec.K_SEARCH_CATEGORIES,false);listener.onSharedPreferenceChanged(prefs,Spec.K_SEARCH_CATEGORIES);
        check(categories.getVisibility()==View.GONE && addresses.getVisibility()==View.VISIBLE,"category row alone hidden");
        check(entries.showVoice(voice) && voice.closes==0,"category toggle leaves voice popup alone");
        values.put(Spec.K_SEARCH_VOICE,false);Cfg.invalidate(Spec.K_SEARCH_VOICE);
        check(voice.closes==1 && !entries.showVoice(voice),"hide existing voice and suppress next popup");
        values.put(Spec.K_SEARCH_CATEGORIES,true);Cfg.invalidate(Spec.K_SEARCH_CATEGORIES);
        check(categories.getVisibility()==View.VISIBLE && !entries.showVoice(voice),"category can return independently");
        values.put(Spec.K_SEARCH_VOICE,true);listener.onSharedPreferenceChanged(prefs,Spec.K_SEARCH_VOICE);
        check(entries.showVoice(voice) && !Cfg.visible(Spec.K_SEARCH_CHIPS),"voice can return with home chips disabled");
        categories.setVisibility(View.INVISIBLE);
        values.put(Spec.K_SEARCH_CATEGORIES,false);Cfg.invalidate(Spec.K_SEARCH_CATEGORIES);
        values.put(Spec.K_SEARCH_CATEGORIES,true);Cfg.invalidate(Spec.K_SEARCH_CATEGORIES);
        check(categories.getVisibility()==View.INVISIBLE,"restore native hidden state");
        System.out.println("BaiduConfigRefreshTest: "+checks+" assertions passed");
    }
}
