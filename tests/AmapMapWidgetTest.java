package org.navkit.geoassist;

import android.content.SharedPreferences;
import android.content.Context;
import android.os.Looper;
import android.view.View;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.*;
import java.util.*;

/** Map promo widgets are unconditionally hidden (no switch), while native map controls stay untouched. */
public final class AmapMapWidgetTest {
    static int checks;
    static final Map<String,Object> values=new HashMap<>();
    static void check(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
    static void set(String name,Object value)throws Exception{Field f=Config.class.getDeclaredField(name);f.setAccessible(true);f.set(null,value);}
    static void flag(boolean on)throws Exception{values.put(Config.K_MAP_PROMO,on);set("expiresAt",0L);}
    public static final class Native {
        int visibility=0,calls;boolean animate;
        public void setVisibility(int value){calls++;visibility=value;}
        public void setVisibility(int value,boolean animated){calls++;visibility=value;animate=animated;}
        public void setContentViewVisibility(int value){calls++;visibility=value;}
    }
    static final class Chain implements XposedInterface.Chain {
        final Object self;final Method method;final Object[] args;int calls;Object[] passed;boolean fail;
        Chain(Object self,Method method,Object... args){this.self=self;this.method=method;this.args=args;}
        public Executable getExecutable(){return method;}public Object getThisObject(){return self;}
        public List<Object> getArgs(){return Arrays.asList(args);}public Object getArg(int i){return args[i];}
        public Object proceed(){return proceed(args);}
        public Object proceed(Object[] changed){
            calls++;passed=changed.clone();if(fail)throw new IllegalStateException("native");
            try{return method.invoke(self,changed);}catch(Exception e){throw new AssertionError(e);}
        }
        public Object proceedWith(Object self){throw new AssertionError("receiver changed");}
        public Object proceedWith(Object self,Object[] args){throw new AssertionError("receiver changed");}
    }
    static Method[] methods;
    public static final class Property {
        final String type;Property(String type){this.type=type;}
        public String getWidgetType(){return type;}
    }
    public static final class Template {
        final Property property;final View view;
        Template(Context c,String type,int visibility){property=new Property(type);view=new View(c);view.setVisibility(visibility);}
        public Property getWidgetProperty(){return property;}
        public View getContentView(){return view;}
    }
    public static final class Container {
        int calls;
        public int addWidget(Template widget,int position){calls++;return position;}
        public void setWidgetVisible(Template widget,int visibility){calls++;if(widget!=null)widget.view.setVisibility(visibility);}
    }
    static void run(XposedInterface.Hooker hook,Chain chain){try{hook.intercept(chain);}catch(Throwable t){throw new AssertionError(t);}}
    public static void main(String[] args)throws Exception{
        SharedPreferences prefs=(SharedPreferences)Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(),new Class[]{SharedPreferences.class},(p,m,a)->{
            if(m.getName().equals("getAll"))return new HashMap<>(values);
            if(m.getName().equals("contains"))return values.containsKey(a[0]);
            if(m.getName().startsWith("get"))return values.getOrDefault(a[0],a[1]);return null;
        });
        set("cached",prefs);set("backend",Config.BACKEND_LOCAL);
        methods=new Method[]{Native.class.getMethod("setVisibility",int.class),Native.class.getMethod("setVisibility",int.class,boolean.class),Native.class.getMethod("setContentViewVisibility",int.class)};
        check(!Config.defaultVisible(Config.K_MAP_PROMO),"map promotion defaults hidden");
        for(boolean legacyPref:new boolean[]{false,true}){
            flag(legacyPref);
            check(!Config.visible(Config.K_MAP_PROMO),"map promotion is always hidden regardless of legacy pref");
            for(Method method:methods)for(int requested:new int[]{0,4,8}){
                Native widget=new Native();Object[] nativeArgs=method.getParameterTypes().length==2?new Object[]{requested,true}:new Object[]{requested};
                Chain c=new Chain(widget,method,nativeArgs);run(AmapMapWidget.visibilityHook(method),c);
                check(c.calls==1&&widget.calls==1,"native setter called once");
                check(widget.visibility==8,"operate activity widget always forced GONE");
                if(nativeArgs.length==2)check(widget.animate&&Boolean.TRUE.equals(c.passed[1]),"native animation argument preserved");
            }
            Chain start=new Chain(new Native(),methods[0],0);
            Object result;try{result=AmapMapWidget.startHook().intercept(start);}catch(Throwable t){throw new AssertionError(t);}
            check(start.calls==0&&Boolean.FALSE.equals(result),"activity presenter always blocked");
        }
        Chain broken=new Chain(new Native(),methods[0],0);broken.fail=true;boolean threw=false;
        try{AmapMapWidget.visibilityHook(methods[0]).intercept(broken);}catch(Throwable t){threw=true;}
        check(threw&&broken.calls==1,"native failure propagated without retry");
        if(Looper.getMainLooper()==null)Looper.prepareMainLooper();
        Class<?> at=Class.forName("android.app.ActivityThread");
        Context context=(Context)at.getMethod("getSystemContext").invoke(at.getMethod("systemMain").invoke(null));
        Method property=Template.class.getMethod("getWidgetProperty"),type=Property.class.getMethod("getWidgetType"),view=Template.class.getMethod("getContentView");
        Method add=Container.class.getMethod("addWidget",Template.class,int.class),show=Container.class.getMethod("setWidgetVisible",Template.class,int.class);
        XposedInterface.Hooker addHook=AmapMapWidget.templateAddHook(property,type,view),showHook=AmapMapWidget.templateVisibilityHook(property,type,view);
        for(String business:new String[]{"template_rank","activity","accompany","gallery","template_mainmapRightTop","template_mainmapRightBottom","unknown"})
            for(int requested:new int[]{0,4,8}){
                Template template=new Template(context,business,requested);Container container=new Container();
                Chain attach=new Chain(container,add,template,7);Object returned;
                try{returned=addHook.intercept(attach);}catch(Throwable t){throw new AssertionError(t);}
                boolean promo=AmapMapWidget.isPromoWidgetType(business);
                check(Integer.valueOf(7).equals(returned)&&attach.calls==1&&container.calls==1,"attachment preserves native result");
                check(template.view.getVisibility()==(promo?8:requested),"promo types hidden; native map controls untouched: "+business);
                Chain visibility=new Chain(container,show,template,requested);run(showHook,visibility);
                check(visibility.calls==1&&container.calls==2,"native container visibility runs once");
                check(template.view.getVisibility()==(promo?8:requested),"future visibility gated only for promo types: "+business);
            }
        Container container=new Container();
        run(showHook,new Chain(container,show,(Object)null,0));
        check(container.calls==1,"null widget uses original native path");
        System.out.println("PASS AmapMapWidgetTest checks="+checks);
    }
}
