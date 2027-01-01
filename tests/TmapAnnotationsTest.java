package org.navkit.tgeo;

import android.content.SharedPreferences;
import android.os.Looper;
import java.lang.reflect.*;
import java.util.*;

/** POI migration, home lifecycle and restoration without ever masking the annotation layer. */
public final class TmapAnnotationsTest {
    private static int checks, commits;
    private static final Map<String,Object> values=new HashMap<>();
    private static void check(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
    private static void set(Object state,String name,Object value)throws Exception{
        Field f=state.getClass().getDeclaredField(name);f.setAccessible(true);f.set(state,value);
    }
    private static int bit(String key){
        int index=Arrays.asList(TmapPoiStyles.KEYS).indexOf(key);
        if(index<0)throw new AssertionError("missing category "+key);
        return 1<<index;
    }
    private static SharedPreferences.Editor editor(){
        Map<String,Object> pending=new HashMap<>();
        return (SharedPreferences.Editor)Proxy.newProxyInstance(SharedPreferences.Editor.class.getClassLoader(),
            new Class[]{SharedPreferences.Editor.class},(p,m,a)->{
                if(m.getName().equals("putBoolean")){pending.put((String)a[0],a[1]);return p;}
                if(m.getName().equals("commit")){commits++;values.putAll(pending);return true;}
                throw new AssertionError(m.getName());
            });
    }
    private static void setup()throws Exception{
        SharedPreferences prefs=(SharedPreferences)Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(),new Class[]{SharedPreferences.class},(p,m,a)->{
            if(m.getName().equals("edit"))return editor();
            if(m.getName().equals("getAll"))return new HashMap<>(values);
            if(m.getName().equals("contains"))return values.containsKey(a[0]);
            if(m.getName().startsWith("get"))return values.getOrDefault(a[0],a[1]);return null;
        });
        for(String key:new String[]{"localCache","resolved"}){Field f=Cfg.class.getDeclaredField(key);f.setAccessible(true);f.set(null,prefs);}
        Field embedded=Cfg.class.getDeclaredField("embState");embedded.setAccessible(true);embedded.set(null,1);
        Cfg.invalidate();
    }
    private static void migration(String old,String... children){
        values.clear();values.put(old,false);Cfg.invalidate();
        int mask=bit(old);
        for(String key:children){
            mask|=bit(key);
            check(!Cfg.explicit(key)&&!Cfg.visible(key)&&!App.read(key),"old preference inherited by "+key);
        }
        check(TmapPoiCategories.hiddenMask()==mask,"only old family inherited "+old);
        check(App.write(children[0],true)&&Cfg.explicit(children[0]),"explicit new choice");
        mask&=~bit(children[0]);
        check(TmapPoiCategories.hiddenMask()==mask,"new choice wins");
        int before=commits;
        check(App.write(old,true)&&commits==before+1,"split siblings frozen atomically");
        mask&=~bit(old);
        check(TmapPoiCategories.hiddenMask()==mask,"old key now independent");
        for(int i=1;i<children.length;i++)check(Cfg.explicit(children[i])&&!App.read(children[i]),"preserved child "+children[i]);
        check(App.write(Spec.K_MAP_ANNOTATIONS,false)&&TmapPoiCategories.hiddenMask()==TmapPoiStyles.ALL,"master hides business points");
        check(App.write(Spec.K_MAP_ANNOTATIONS,true)&&TmapPoiCategories.hiddenMask()==mask,"master retains selections");
    }
    public static final class Sdk {
        public Object mMapEngine=this,mJNIWrapper=this,mTXMap=this;
        int renderCalls, writes;boolean fail;String path="derived";float enabled=-1f;
        public Sdk getMapRenderController(){return this;}
        public void setContentVisible(int type,boolean value){renderCalls++;}
        public Sdk getStylizationController(){return this;}
        public void setStylizationAssetPath(String path){
            writes++;if(fail)throw new IllegalStateException("temporary");this.path=path;
        }
        public void setStylizationParam(String key,float value){enabled=value;}
    }
    public static final class Base {
        public Sdk map;Boolean home=true;
        public Base getSceneSwitch(){return this;}
        public Boolean isHomePage(){return home;}
    }
    private static Object derivative(Sdk sdk)throws Exception{
        Method state=TmapPoiCategories.class.getDeclaredMethod("state",Object.class);state.setAccessible(true);
        Object s=state.invoke(TmapPoiCategories.INSTANCE,sdk);
        sdk.path="derived";
        set(s,"applied","derived");set(s,"original","native");set(s,"enabled",0f);
        return s;
    }
    public static void main(String[] ignored)throws Exception{
        if(Looper.getMainLooper()==null)Looper.prepareMainLooper();
        setup();
        migration("ui_poi_transport","ui_poi_metro","ui_poi_bus","ui_poi_parking","ui_poi_fuel","ui_poi_charging","ui_poi_auto");
        migration("ui_poi_leisure","ui_poi_entertainment","ui_poi_sports");
        migration("ui_poi_services","ui_poi_office","ui_poi_restroom");
        values.clear();Cfg.invalidate();
        for(String key:TmapPoiStyles.KEYS){
            check(App.write(key,false)&&TmapPoiCategories.hiddenMask()==bit(key),"single hidden "+key);
            check(App.write(key,true)&&TmapPoiCategories.hiddenMask()==0,"single restored "+key);
        }
        for(String key:TmapPoiStyles.KEYS)check(App.write(key,false),"turn off "+key);
        check(TmapPoiCategories.hiddenMask()==TmapPoiStyles.ALL,"manual all-off equals master");
        values.put(Spec.K_MAP_ANNOTATIONS,false);Cfg.invalidate();
        Method bind=TmapAnnotations.class.getDeclaredMethod("bind",Object.class);bind.setAccessible(true);
        Base b=new Base();bind.invoke(TmapAnnotations.INSTANCE,b);
        Sdk first=new Sdk();b.map=first;TmapAnnotations.refresh();
        Object s=derivative(first);
        Method home=TmapPoiCategories.class.getDeclaredMethod("homeStyle",s.getClass());home.setAccessible(true);
        check((Boolean)home.invoke(TmapPoiCategories.INSTANCE,s),"late engine bound on home");
        set(s,"sceneObserved",true);
        for(Integer scene:new Integer[]{null,0,1,36,42}){
            set(s,"scene",scene);
            boolean expected=scene!=null&&(scene==0||scene==36);
            check((Boolean)home.invoke(TmapPoiCategories.INSTANCE,s)==expected,"style scene guard "+scene);
        }
        set(s,"scene",0);
        b.home=false;first.fail=true;TmapAnnotations.refresh();
        check(first.writes==1&&"derived".equals(first.path),"failed restore pending");
        first.fail=false;TmapPoiCategories.refresh();
        check("native".equals(first.path)&&first.enabled==0f,"native restore retries with original disabled flag");
        check(!(Boolean)home.invoke(TmapPoiCategories.INSTANCE,s),"search overrides stale home scene");
        b.home=true;TmapAnnotations.refresh();derivative(first);
        Sdk second=new Sdk();b.map=second;TmapAnnotations.refresh();
        check("native".equals(first.path),"old engine restored on replacement");
        derivative(second);b.home=null;TmapAnnotations.refresh();
        check("native".equals(second.path),"unknown scene stays native");
        b.home=true;TmapAnnotations.refresh();derivative(second);
        Method detach=TmapAnnotations.class.getDeclaredMethod("detach",Object.class);detach.setAccessible(true);
        detach.invoke(TmapAnnotations.INSTANCE,b);
        check("native".equals(second.path),"detach restores original");
        check(first.renderCalls==0&&second.renderCalls==0,"road and place labels never toggled");
        System.out.println("PASS TmapAnnotationsTest checks="+checks);
    }
}
