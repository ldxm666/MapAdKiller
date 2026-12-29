package org.navkit.tgeo;
import android.content.SharedPreferences;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.*;import java.util.*;
/** Verify the optional native banner and the independent billboard across preference changes. */
public final class TmapHomeBannerTest {
 static int checks;static final Map<String,Object> values=new HashMap<>();
 static void check(boolean ok,String name){checks++;if(!ok)throw new AssertionError(name);}
 static void flag(boolean on){values.put(Spec.K_HOME_BANNER,on);Cfg.invalidate();}
 public static class Promo{}
 public static class Native {
  boolean image=true,animation=true,clickMask=true,billboard=true;int calls;
  private void update(Promo data){calls++;image=animation=clickMask=data!=null;}
 }
 static class Chain implements XposedInterface.Chain{
  final Native self;final Object[] args;int calls;Object passed;boolean fail;
  Chain(Native v,Promo p){self=v;args=new Object[]{p};}
  public Executable getExecutable(){return null;}public Object getThisObject(){return self;}
  public List<Object> getArgs(){return Arrays.asList(args);}public Object getArg(int i){return args[i];}
  public Object proceed(){return proceed(args);}
  public Object proceed(Object[] a){calls++;if(fail)throw new IllegalStateException("native");passed=a[0];self.update((Promo)a[0]);return "native";}
  public Object proceedWith(Object t){throw new AssertionError("receiver");}public Object proceedWith(Object t,Object[] a){throw new AssertionError("receiver");}
 }
 static Object run(XposedInterface.Hooker h,Chain c){try{return h.intercept(c);}catch(Throwable t){throw new AssertionError(t);}}
 public static void main(String[] args)throws Exception{
  SharedPreferences prefs=(SharedPreferences)Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(),new Class[]{SharedPreferences.class},(p,m,a)->{
   if(m.getName().equals("getAll"))return new HashMap<>(values);
   if(m.getName().equals("contains"))return values.containsKey(a[0]);
   if(m.getName().startsWith("get"))return values.getOrDefault(a[0],a[1]);return null;
  });
  for(String n:new String[]{"localCache","resolved"}){Field f=Cfg.class.getDeclaredField(n);f.setAccessible(true);f.set(null,prefs);}
  Field e=Cfg.class.getDeclaredField("embState");e.setAccessible(true);e.set(null,1);Cfg.invalidate();
  check(!Spec.defaultVisible(Spec.K_HOME_BANNER),"marketing hidden by default");
  Method render=Native.class.getDeclaredMethod("update",Promo.class);render.setAccessible(true);
  Field u=TmapHomeBanner.class.getDeclaredField("update");u.setAccessible(true);u.set(null,render);
  XposedInterface.Hooker hook=TmapHomeBanner.bannerHook();Promo promo=new Promo();Native v=new Native();
  for(int bits=0;bits<16;bits++){
   values.put(Spec.K_HOME_FEED,(bits&2)!=0);values.put(Spec.K_MAP_ICONS,(bits&4)!=0);values.put(Spec.K_SEEK_CHIPS,(bits&8)!=0);flag((bits&1)!=0);
   boolean show=(bits&1)!=0;
   check(Cfg.visible(Spec.K_HOME_BANNER)==show,"stored banner switch applies");
   Chain c=new Chain(v,promo);check(run(hook,c).equals("native"),"native result preserved");
   check(c.calls==1,"native cleanup called once");
   check(c.passed==(show?promo:null),"native banner arg matches switch");
   check(v.billboard,"business billboard retained");
  }
  flag(false);TmapHomeBanner.refresh();
  check(!v.image&&!v.animation&&!v.clickMask,"image, animation and touch mask removed together");
  int before=v.calls;TmapHomeBanner.refresh();check(v.calls==before,"unchanged state does not reload");
  Chain resume=new Chain(v,promo);check(run(TmapHomeBanner.resumeHook(),resume)==null&&resume.calls==0,"resume cannot revive hidden promotion");
  flag(true);TmapHomeBanner.refresh();
  check(v.image&&v.animation&&v.clickMask,"refresh restores original marketing data");
  resume=new Chain(v,promo);check("native".equals(run(TmapHomeBanner.resumeHook(),resume))&&resume.calls==1,"resume continues if the banner is enabled");
  Chain broken=new Chain(v,promo);broken.fail=true;boolean threw=false;try{hook.intercept(broken);}catch(Throwable t){threw=true;}check(threw&&broken.calls==1,"native failures propagate without retry");
  values.put("tool_naicha_diandian",true);Cfg.invalidate();
  check(Cfg.toolVisible("naicha_diandan")&&Cfg.toolVisible("naicha_diandian"),"old saved key controls both native IDs");
  values.put("tool_naicha_diandan",false);Cfg.invalidate();
  check(!Cfg.toolVisible("naicha_diandan")&&!Cfg.toolVisible("naicha_diandian"),"current key wins if both are saved");
  check(Cfg.explicit(Spec.toolKey("naicha_diandian")),"aliased tool counts as explicit");
  check("920001287".equals(TmapMineDynamic.pageVersion("/cache/kuiklyPersonalCenter.920001287/kuikly_dynamic.apk")),"personal-center loader selected");
  check(TmapMineDynamic.pageVersion("/cache/kuiklyPoi.920001287/kuikly_dynamic.apk")==null,"unrelated Kuikly loader untouched");
  check("920004960".equals(TmapMineDynamic.bundleVersion("/cache/kuiklyPoi.920004960/kuikly_dynamic.apk","kuiklyPoi")),"poi dynamic loader selected");
  check("920008029".equals(TmapMineDynamic.bundleVersion("/cache/kuiklyRoute.920008029/kuikly_dynamic.apk","kuiklyRoute")),"route dynamic loader selected");
  // T1 search hotword & T3 login points subtitle helpers
  check(TmapAds.isPromoSearchHint("演出 梦回青城","","",""),"promo search hotword detected");
  check(TmapAds.isPromoSearchHint("搜索地点","{\"vl\":1}","",""),"VL promo search hint detected");
  check(!TmapAds.isPromoSearchHint("搜索地点","","",""),"default clean search placeholder preserved");
  check(TmapMine.isPromoLoginSubtitle("前往积分中心领取奖励"),"logged-out points subtitle stripped");
  check(TmapMine.isPromoLoginSubtitle("积分、打车券、惊喜升舱、热门皮肤，等你领！"),"promo login guide stripped");
  check(!TmapMine.isPromoLoginSubtitle("https://map.qq.com/login"),"login redirect URL never stripped");
  System.out.println("PASS TmapHomeBannerTest checks="+checks);
 }
}
