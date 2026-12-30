"""Run the compiled production badge/slider adapters on a deterministic mock Android view tree.
When supplied, test against the actual 1635 vector XML. No device or pixel-equivalence claim.
"""
from pathlib import Path
import os
import re
import subprocess

# Minimal ABI-faithful stand-ins only for the public view calls exercised by these adapters.
STUBS = {
"android.os.SystemClock": "public static long now; public static long uptimeMillis(){return now;}",
"android.os.Looper": "public static Looper current; private static final Looper MAIN=new Looper(); public static Looper getMainLooper(){return current!=null?current:MAIN;} public static Looper myLooper(){return current;}",
"android.os.Handler": """public final Looper loop=new Looper(); public Looper getLooper(){return loop;}
public final java.util.List<Runnable> jobs=new java.util.ArrayList<>(); public boolean post(Runnable r){return jobs.add(r);}""",
"android.animation.TimeInterpolator@i": "float getInterpolation(float input);",
"android.view.animation.Interpolator@i": "float getInterpolation(float input);",
"android.view.animation.LinearInterpolator@e Object implements android.animation.TimeInterpolator": "public float getInterpolation(float i){return i;}",
"android.animation.Animator": """public interface AnimatorListener{void onAnimationStart(Animator a);void onAnimationCancel(Animator a);void onAnimationEnd(Animator a);void onAnimationRepeat(Animator a);}
public void addListener(AnimatorListener l){} public void cancel(){} public void start(){}""",
"android.animation.AnimatorListenerAdapter@e Object implements Animator.AnimatorListener": "public void onAnimationStart(Animator a){} public void onAnimationCancel(Animator a){} public void onAnimationEnd(Animator a){} public void onAnimationRepeat(Animator a){}",
"android.animation.ValueAnimator@e Animator": """public static boolean animations=true; public static boolean areAnimatorsEnabled(){return animations;}
public static ValueAnimator last;
public interface AnimatorUpdateListener{void onAnimationUpdate(ValueAnimator a);}
public float frac; public long dur; public boolean started,cancelled;
public final java.util.List<AnimatorUpdateListener> ups=new java.util.ArrayList<>();
public final java.util.List<AnimatorListener> lsn=new java.util.ArrayList<>();
public static ValueAnimator ofFloat(float... v){return last=new ValueAnimator();}
public ValueAnimator setDuration(long d){dur=d;return this;}
public void setInterpolator(TimeInterpolator i){}
public void addUpdateListener(AnimatorUpdateListener l){ups.add(l);}
@Override public void addListener(AnimatorListener l){lsn.add(l);}
public float getAnimatedFraction(){return frac;}
public void start(){started=true;step(0f);}
public void step(float f){frac=f;for(var u:java.util.List.copyOf(ups))u.onAnimationUpdate(this);if(f>=1f)for(var l:java.util.List.copyOf(lsn))l.onAnimationEnd(this);}
public void cancel(){cancelled=true;for(var l:java.util.List.copyOf(lsn)){l.onAnimationCancel(this);l.onAnimationEnd(this);}}""",
"android.content.Context": "public android.content.res.Resources.Theme getTheme(){return null;}",
"android.util.DisplayMetrics": "public float density=2;",
"android.content.res.XmlResourceParser@i": """int next();int getEventType(); String getName();
float getAttributeFloatValue(String ns,String k,float d); String getAttributeValue(String ns,String k); void close();""",
"android.content.res.Resources": """public static class Theme {}
public android.util.DisplayMetrics dm=new android.util.DisplayMetrics();
public android.util.DisplayMetrics getDisplayMetrics(){return dm;}
public static String path;
public static int badgeColor=0x73FFFFFF;
public int getIdentifier(String n,String t,String p){
 return switch(n){case "vocal_on"->42;case "ic_nowplaying_vocal"->43;case "vocal_off"->44;
  case "karaoke_badge"->50;case "audio_badge_with_text"->51;case "audio_badge_no_text"->52;
  case "audio_badge_color"->53;case "karaoke_badge_text"->54;default->0;};
}
public int getColor(int id,Theme t){return id==53?badgeColor:0;}
public XmlResourceParser getXml(int id){return new XmlResourceParser(){
int i;public int next(){return ++i>2?1:2;} public int getEventType(){return 2;}
public String getName(){return i==1?"vector":"path";} public float getAttributeFloatValue(String n,String k,float d){return 36;}
public String getAttributeValue(String n,String k){return path;} public void close(){}
};}""",
"android.graphics.Color": "public static final int WHITE=0xFFFFFFFF,TRANSPARENT=0; public static int argb(int a,int r,int g,int b){return a<<24|r<<16|g<<8|b;}",
"android.graphics.ColorFilter": "", "android.graphics.Typeface": "",
"android.graphics.PixelFormat": "public static final int TRANSLUCENT=-3;",
"android.graphics.Path": """public enum FillType{EVEN_ODD} public FillType fill;public int moves,cubics;
public void setFillType(FillType f){fill=f;} public void moveTo(float x,float y){moves++;}
public void lineTo(float x,float y){} public void cubicTo(float a,float b,float c,float d,float e,float f){cubics++;}
public void quadTo(float a,float b,float x,float y){} public void close(){}""",
"android.graphics.Xfermode": "",
"android.graphics.PorterDuff": "public enum Mode{DST_OUT,SRC_IN}",
"android.graphics.PorterDuffXfermode@e Xfermode": "public PorterDuff.Mode mode;public PorterDuffXfermode(PorterDuff.Mode m){mode=m;}",
"android.graphics.Rect": """public int left,top,right,bottom; public int width(){return right-left;} public int height(){return bottom-top;}
public float exactCenterX(){return .5f*(right+left);} public float exactCenterY(){return .5f*(bottom+top);}
public boolean isEmpty(){return width()<=0||height()<=0;}""",
"android.graphics.RectF": """public float left,top,right,bottom;
public RectF(){} public RectF(float a,float b,float c,float d){set(a,b,c,d);}
public void set(float a,float b,float c,float d){left=a;top=b;right=c;bottom=d;}
public void set(Rect r){set(r.left,r.top,r.right,r.bottom);} public float width(){return right-left;} public float height(){return bottom-top;}
public void offset(float x,float y){left+=x;right+=x;top+=y;bottom+=y;}""",
"android.graphics.Matrix": "public float tx,ty; public boolean mapRect(RectF r){return true;} public void setTranslate(float x,float y){tx=x;ty=y;}",
"android.graphics.Shader": "public enum TileMode{CLAMP} public Matrix matrix; public void setLocalMatrix(Matrix m){matrix=m;}",
"android.graphics.LinearGradient@e Shader": """public float x0,y0,x1,y1; public int c0,c1;
public LinearGradient(float a,float b,float c,float d,int e,int f,TileMode m){x0=a;y0=b;x1=c;y1=d;c0=e;c1=f;}""",
"android.graphics.Paint": """public static final int ANTI_ALIAS_FLAG=1;
public enum Align{LEFT,CENTER,RIGHT} public int alpha,color,shadowColor; public float shadowRadius; public Shader shader;
public Paint(int flags){}
public Xfermode mode;public Xfermode setXfermode(Xfermode m){return mode=m;}
public Typeface setTypeface(Typeface t){return t;} public void setTextSize(float f){}
public void setColor(int c){color=c;alpha=c>>>24;} public void setAlpha(int a){alpha=a;}
public void setTextAlign(Align a){} public float measureText(String s){return s.length()*12;}
public float ascent(){return -11;} public float descent(){return 3;} public ColorFilter setColorFilter(ColorFilter f){return f;}
public void setShadowLayer(float r,float dx,float dy,int c){shadowRadius=r;shadowColor=c;}
public void clearShadowLayer(){shadowRadius=0;shadowColor=0;}
public Shader setShader(Shader s){return shader=s;}""",
"android.graphics.Canvas": """public int paths,texts,rects,layers,alpha,layerAlpha,fillColor,shadowColor,depth;
public float sx=1,sy=1,tx,ty,angle,lastScaleX=1,shadowRadius,shaderTx=Float.NaN;
public boolean clipped,usedShader; public String last; public Xfermode lastRectMode;
public record Ink(Path p,float x,float y,float sx,float sy,int alpha,Xfermode mode,float angle){
 public float mapX(float u,float v){double a=Math.toRadians(angle);return x+sx*(float)(Math.cos(a)*u-Math.sin(a)*v);}
 public float mapY(float u,float v){double a=Math.toRadians(angle);return y+sy*(float)(Math.sin(a)*u+Math.cos(a)*v);}
}
public java.util.List<Ink> ink=new java.util.ArrayList<>();float[][] stack=new float[16][];
public boolean getClipBounds(Rect r){return !clipped;}
public int save(){stack[depth]=new float[]{sx,sy,tx,ty,angle};return ++depth;}
public int saveLayer(RectF b,Paint p){layers++;layerAlpha=p!=null?p.alpha:255;return save();}
public void rotate(float degrees){angle+=degrees;}
public void translate(float x,float y){double a=Math.toRadians(angle);
 tx+=sx*(Math.cos(a)*x-Math.sin(a)*y);ty+=sy*(Math.sin(a)*x+Math.cos(a)*y);}
public void scale(float x,float y){sx*=x;sy*=y;}
public void restoreToCount(int n){float[] s=stack[depth=n-1];sx=s[0];sy=s[1];tx=s[2];ty=s[3];angle=s[4];}
public void drawPath(Path p,Paint a){paths++;ink.add(new Ink(p,tx,ty,sx,sy,a.alpha,a.mode,angle));}
public void drawText(String s,float x,float y,Paint p){last=s;alpha=p.alpha;lastScaleX=sx;shadowRadius=p.shadowRadius;shadowColor=p.shadowColor;texts++;}
public void drawRect(RectF r,Paint p){rects++;lastRectMode=p.mode;fillColor=p.color;usedShader=p.shader!=null;if(p.shader!=null&&p.shader.matrix!=null)shaderTx=p.shader.matrix.tx;}""",
"android.graphics.drawable.Drawable": """public final android.graphics.Rect r=new android.graphics.Rect();
public android.graphics.Rect getBounds(){return r;} public void setBounds(int a,int b,int c,int d){r.left=a;r.top=b;r.right=c;r.bottom=d;}
public void invalidateSelf(){} public void draw(android.graphics.Canvas c){} public void setAlpha(int a){}
public void setColorFilter(android.graphics.ColorFilter f){} public int getOpacity(){return -3;}""",
"android.view.ViewPropertyAnimator": "public int cancels; public void cancel(){cancels++;}",
"android.view.ViewParent@i": "",
"android.view.ViewTreeObserver": """public interface OnPreDrawListener{boolean onPreDraw();}
public interface OnWindowFocusChangeListener{void onWindowFocusChanged(boolean b);}
public java.util.List<OnPreDrawListener> draws=new java.util.ArrayList<>();
public java.util.List<OnWindowFocusChangeListener> focuses=new java.util.ArrayList<>();
public void addOnPreDrawListener(OnPreDrawListener l){draws.add(l);} public void removeOnPreDrawListener(OnPreDrawListener l){draws.remove(l);}
public void addOnWindowFocusChangeListener(OnWindowFocusChangeListener l){focuses.add(l);} public void removeOnWindowFocusChangeListener(OnWindowFocusChangeListener l){focuses.remove(l);}
public boolean isAlive(){return true;} public void predraw(){java.util.List.copyOf(draws).forEach(OnPreDrawListener::onPreDraw);}""",
"android.view.ViewOverlay": """public final java.util.List<android.graphics.drawable.Drawable> ink=new java.util.ArrayList<>();
public void add(android.graphics.drawable.Drawable d){ink.add(d);} public void remove(android.graphics.drawable.Drawable d){ink.remove(d);}""",
"android.view.ViewGroupOverlay@e ViewOverlay": "",
"android.view.View": """public static final int VISIBLE=0,INVISIBLE=4,GONE=8;
public int layer=2,id; public View child,off; public boolean emptyClip;public int invalidations;
public android.graphics.drawable.Drawable bg=new android.graphics.drawable.Drawable();
public ViewPropertyAnimator anim=new ViewPropertyAnimator();
public android.content.Context ctx=new android.content.Context();
public android.content.res.Resources res=new android.content.res.Resources();
public android.graphics.drawable.Drawable getBackground(){return bg;}
public View findViewById(int n){return id==n?this:n==44&&off!=null?off:child==null?null:child.findViewById(n);}
public int getLayerType(){return layer;}
public boolean getClipBounds(android.graphics.Rect r){if(emptyClip)r.left=r.right=0;return emptyClip;}
public interface OnAttachStateChangeListener {void onViewAttachedToWindow(View v); void onViewDetachedFromWindow(View v);}
public ViewParent parent; public boolean attached=true,focus=true,enabled=true;
public int vis,windowVis,x,y,w=32,h=32; public float alpha=1,scaleX=1,scaleY=1;
public ViewGroupOverlay overlay=new ViewGroupOverlay(); public final ViewTreeObserver tree=new ViewTreeObserver();
public final java.util.List<OnAttachStateChangeListener> ls=new java.util.ArrayList<>(); public final java.util.List<Runnable> jobs=new java.util.ArrayList<>();
public void addOnAttachStateChangeListener(OnAttachStateChangeListener l){ls.add(l);} public void removeOnAttachStateChangeListener(OnAttachStateChangeListener l){ls.remove(l);}
public void attach(boolean b){attached=b;for(var a:java.util.List.copyOf(ls))if(b)a.onViewAttachedToWindow(this);else a.onViewDetachedFromWindow(this);}
public void focus(boolean b){focus=b;for(var a:java.util.List.copyOf(tree.focuses))a.onWindowFocusChanged(b);}
public ViewTreeObserver getViewTreeObserver(){return tree;} public boolean isAttachedToWindow(){return attached;} public boolean hasWindowFocus(){return focus;}
public int getVisibility(){return vis;} public void setVisibility(int v){vis=v;}
public int getWindowVisibility(){return windowVis;} public boolean isShown(){return vis==0&&attached&&(parent==null||((View)parent).isShown());}
public boolean isEnabled(){return enabled;} public float getAlpha(){return alpha;} public void setAlpha(float a){alpha=a;}
public float getScaleX(){return scaleX;} public float getScaleY(){return scaleY;}
public void setScaleX(float s){scaleX=s;} public void setScaleY(float s){scaleY=s;}
public ViewPropertyAnimator animate(){return anim;}
public ViewParent getParent(){return parent;}
public int getLeft(){return x;} public int getTop(){return y;} public int getBottom(){return y+h;} public int getWidth(){return w;} public int getHeight(){return h;}
public int getPaddingLeft(){return 0;} public int getPaddingRight(){return 0;} public int getPaddingTop(){return 0;} public int getPaddingBottom(){return 0;}
public int getScrollX(){return 0;} public int getScrollY(){return 0;} public void getLocationInWindow(int[] v){v[0]=x;v[1]=y;}
public android.content.Context getContext(){return ctx;}
public android.content.res.Resources getResources(){return res;}
public ViewOverlay getOverlay(){return overlay;} public void invalidate(){invalidations++;}
public void postOnAnimation(Runnable r){jobs.add(r);} public void postOnAnimationDelayed(Runnable r,long ms){jobs.add(r);} public boolean postDelayed(Runnable r,long ms){return jobs.add(r);}
public boolean removeCallbacks(Runnable r){return jobs.removeIf(job->job==r);}""",
"android.view.ViewGroup@e View implements ViewParent": """public final java.util.List<View> kids=new java.util.ArrayList<>();
public void add(View v){kids.add(v);v.parent=this;}
@Override public View findViewById(int n){View own=super.findViewById(n);if(own!=null)return own;for(var k:kids){View f=k.findViewById(n);if(f!=null)return f;}return null;}
public ViewGroupOverlay getOverlay(){return overlay;}""",
"com.apple.android.music.common.views.MaskingView@e android.view.View": """
public android.graphics.drawable.Drawable mask=new android.graphics.drawable.Drawable();
public int originals;public Integer mw,mh;public android.graphics.drawable.Drawable getDrawableMask(){return mask;}
public void onDraw(android.graphics.Canvas c){originals++;}
public void resize(int width,int height,Integer size,int paddingLeft,int paddingBottom){
 w=width;h=height;mw=mh=size;
 int s=size==null?36:size,left=Math.max(paddingLeft,(w-s)/2),bottom=h-paddingBottom;
 mask.setBounds(left,bottom-s,left+s,bottom);
}""",
"com.apple.android.music.common.views.VocalAttenuationControl": "public enum d { OFF, ON, DRAGGING }",
"com.apple.android.music.player.fragment.PlayerLyricsViewFragment": """
public android.view.View root; public int hostC2Runs;
public android.view.View getView(){return root;}
public void C2(com.apple.android.music.common.views.VocalAttenuationControl.d state){hostC2Runs++;}""",
"android.widget.ImageView@e android.view.View": """public android.graphics.drawable.Drawable icon;
 public android.graphics.drawable.Drawable getDrawable(){return icon;} public android.graphics.Matrix getImageMatrix(){return new android.graphics.Matrix();}""",
"android.widget.TextView@e android.view.View": "public float getTextSize(){return 16;} public android.graphics.Typeface getTypeface(){return null;}",
"com.excent.audioenhancer.SingBadgeState": """public static final SingBadgeState INSTANCE=new SingBadgeState();
public boolean enabled,avoid,iosTakeover; public long seq=1; public long completedExitSeq=-1;
public boolean isSingEnabled(){return enabled;} public boolean isSingBadgeAvoidanceActive(){return avoid;}
public static boolean isIosTakeoverActive(){return INSTANCE.iosTakeover;}
public long getTransitionSeq(){return seq;}
public static void completeExit(long s){INSTANCE.completedExitSeq=s;INSTANCE.avoid=false;INSTANCE.seq++;}
public void nativeGlow(Object t,boolean b){}""",
"com.excent.audioenhancer.LyricsControls": "public boolean held; public void singGlow(android.view.View v,boolean b){held=b;}",
}
TEST = r"""
package com.excent.audioenhancer;
import android.view.*; import android.widget.*; import android.graphics.Canvas; import android.os.SystemClock;
import android.animation.ValueAnimator; import android.graphics.drawable.Drawable;
import com.apple.android.music.common.views.MaskingView;
import com.apple.android.music.common.views.VocalAttenuationControl;
import com.apple.android.music.player.fragment.PlayerLyricsViewFragment;
import com.excent.audioenhancer.host.SingBadgeHost;
import com.excent.audioenhancer.ui.chrome.SingBadgeTransitionStateMachine;
import com.excent.audioenhancer.ui.chrome.SingMicChrome;
import com.excent.audioenhancer.ui.chrome.SingMicStateMachine;
import com.excent.audioenhancer.ui.chrome.SingQualityBadgeAnimator;
import dev.amenhancer.plugin.api.*;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
public class SingChromeAdapterChecks {
 static int n; static void check(boolean c,String s){n++;if(!c)throw new AssertionError(s);}
 static void empty(View v,String s){check(v.overlay.ink.isEmpty()&&v.jobs.isEmpty(),s);}
 static void draw(View glyph,long time){SystemClock.now=time;for(var j:java.util.List.copyOf(glyph.jobs)){glyph.jobs.remove(j);j.run();}glyph.tree.predraw();}
 static void tick(View group,long time){SystemClock.now=time;for(var j:java.util.List.copyOf(group.jobs)){group.jobs.remove(j);j.run();}}
 static class Host {
  PluginInterceptor hook;
  PluginHooks hooks=(PluginHooks)Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{PluginHooks.class},(p,m,args)->{
   check(m.getName().equals("intercept")&&((Method)args[0]).getName().equals("onDraw"),"only onDraw");
   hook=(PluginInterceptor)args[2];return (PluginRegistration)()->hook=null;
  });
  Canvas render(MaskingView v,boolean original) throws Throwable {
   Canvas c=new Canvas();int before=v.originals;
   if(hook==null)v.onDraw(c);
   else hook.intercept((PluginChain)Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{PluginChain.class},(p,m,args)->{
    switch(m.getName()){
     case "getArg":return c;
     case "getThisObject":return v;
     case "proceed":v.onDraw(c);return null;
     default:throw new AssertionError(m);
    }
   }));
   check(v.originals==before+(original?1:0)&&((c.paths==0)==original),"exactly one native or vector pass");
   check(c.depth==0&&c.sx==1&&c.ty==0&&c.angle==0,"canvas restored");
   for(var ink:c.ink)check(ink.mode() instanceof android.graphics.PorterDuffXfermode xf
      &&xf.mode==android.graphics.PorterDuff.Mode.DST_OUT,"DST_OUT");
   return c;
  }
 }
 static void near(float a,float b,String msg){check(Math.abs(a-b)<.001f,msg+" "+a+" vs "+b);}
 static void badgeTakeoverHook() throws Throwable {
  android.os.Looper.current=android.os.Looper.getMainLooper();
  final PluginHook[] installed={null};
  final Method[] target={null};
  PluginHooks hooks=(PluginHooks)Proxy.newProxyInstance(Host.class.getClassLoader(),new Class[]{PluginHooks.class},(p,m,args)->{
   check(m.getName().equals("hook")&&!((Boolean)args[1]),"nonexclusive before-hook");
   target[0]=(Method)args[0];installed[0]=(PluginHook)args[2];return (PluginRegistration)()->installed[0]=null;
  });
  int[] toggled={0};
  boolean[] bindOk={true};
  PluginRegistration reg=SingBadgeHost.installNativeBadgeTakeover(
    Host.class.getClassLoader(),hooks,"com.apple.android.music",v->{toggled[0]++;return bindOk[0];});
  check(reg!=null&&installed[0]!=null&&target[0].getName().equals("C2"),"hooks PlayerLyricsViewFragment.C2");
  PlayerLyricsViewFragment frag=new PlayerLyricsViewFragment();
  // Missing karaoke_badge / karaoke_badge_text must fail open so host keeps native C2 animation.
  ViewGroup missing=new ViewGroup();frag.root=missing;
  PluginCall noSlot=new PluginCall(target[0],frag,new Object[]{VocalAttenuationControl.d.ON},null,null);
  installed[0].before(noSlot);
  check(!noSlot.isOutcomeChanged()&&toggled[0]==0,"fails open when root lacks bindable badge views");
  ViewGroup root=new ViewGroup();ViewGroup karaoke=new ViewGroup();karaoke.id=50;karaoke.vis=View.VISIBLE;karaoke.alpha=1f;
  TextView label=new TextView();label.id=54;karaoke.add(label);root.add(karaoke);frag.root=root;
  // Failed slot bind callback must also fail open without hiding host karaoke_badge.
  bindOk[0]=false;
  PluginCall bindFail=new PluginCall(target[0],frag,new Object[]{VocalAttenuationControl.d.ON},null,null);
  installed[0].before(bindFail);
  check(!bindFail.isOutcomeChanged()&&karaoke.vis==View.VISIBLE&&karaoke.alpha==1f&&toggled[0]==1,
    "fails open when bind callback returns false");
  bindOk[0]=true;toggled[0]=0;
  // ON is suppressed and clears stale host karaoke_badge visibility once bound.
  PluginCall onCall=new PluginCall(target[0],frag,new Object[]{VocalAttenuationControl.d.ON},null,null);
  installed[0].before(onCall);
  check(onCall.isOutcomeChanged()&&karaoke.vis==View.INVISIBLE&&karaoke.alpha==0f&&toggled[0]==1,"suppresses C2(ON)");
  // OFF is also suppressed (no Android Sing Off banner).
  PluginCall offCall=new PluginCall(target[0],frag,new Object[]{VocalAttenuationControl.d.OFF},null,null);
  installed[0].before(offCall);
  check(offCall.isOutcomeChanged()&&toggled[0]==2,"suppresses C2(OFF)");
  // DRAGGING passes through untouched.
  PluginCall dragCall=new PluginCall(target[0],frag,new Object[]{VocalAttenuationControl.d.DRAGGING},null,null);
  installed[0].before(dragCall);
  check(!dragCall.isOutcomeChanged(),"leaves C2(DRAGGING) untouched");
  reg.close();
  check(installed[0]==null,"takeover registration closes cleanly");
 }
 static void iosBadgeLifecycle() throws Throwable {
  String pkg="com.apple.android.music";
  SingBadgeTransitionStateMachine shared=new SingBadgeTransitionStateMachine();
  LyricsControls timer=new LyricsControls();
  TextView text=new TextView();
  ViewGroup lyricsGroup=new ViewGroup();lyricsGroup.w=280;lyricsGroup.h=28;
  View lyricsBadge=new View();lyricsBadge.id=50;lyricsBadge.vis=View.INVISIBLE;lyricsBadge.y=2;lyricsBadge.h=24;
  View quality=new View();quality.id=51;quality.vis=View.VISIBLE;quality.alpha=1f;
  lyricsGroup.add(lyricsBadge);lyricsGroup.add(quality);

  SingBadgeSlot lyricsSlot=new SingBadgeSlot(lyricsBadge,text,"唱歌",()->timer,shared,pkg);
  SingBadgeState.INSTANCE.iosTakeover=true;
  SingBadgeState.INSTANCE.enabled=true;SingBadgeState.INSTANCE.avoid=true;SingBadgeState.INSTANCE.seq=10;
  SingBadgeState.INSTANCE.completedExitSeq=-1;
  SystemClock.now=1000;
  lyricsSlot.refresh();
  // Serial handoff: while sibling Lossless badge is still fading out, Sing stays invisible (YIELDING).
  check(lyricsGroup.overlay.ink.isEmpty()&&lyricsGroup.jobs.size()==1&&!timer.held,"yields invisibly while sibling quality fades");
  // A hidden second page syncing while the visible page is yielding must NOT prematurely start SWEEPING.
  ViewGroup hiddenOther=new ViewGroup();hiddenOther.w=280;hiddenOther.h=28;hiddenOther.vis=View.INVISIBLE;
  View hiddenBadge=new View();hiddenBadge.id=50;hiddenBadge.vis=View.INVISIBLE;hiddenBadge.y=2;hiddenBadge.h=24;
  hiddenOther.add(hiddenBadge);
  SingBadgeSlot hiddenSlot=new SingBadgeSlot(hiddenBadge,text,"唱歌",()->timer,shared,pkg);
  hiddenSlot.refresh();
  check(shared.phase()==SingBadgeTransitionStateMachine.Phase.YIELDING&&lyricsGroup.overlay.ink.isEmpty(),
    "hidden sibling page refresh cannot prematurely end YIELDING");
  tick(lyricsGroup,1125);
  check(shared.phase()==SingBadgeTransitionStateMachine.Phase.YIELDING&&lyricsGroup.overlay.ink.isEmpty(),
    "no overlap at 125ms while quality badge is still fading out");
  hiddenSlot.close();
  tick(lyricsGroup,1150);
  check(lyricsGroup.overlay.ink.isEmpty()&&lyricsGroup.jobs.size()==1,"still yielding before sibling finishes");
  // Quality badge finishes 250ms fade-out -> Sing enters SWEEPING at t=0.
  quality.vis=View.INVISIBLE;quality.alpha=0f;
  tick(lyricsGroup,1250);
  check(lyricsGroup.overlay.ink.size()==1&&lyricsGroup.jobs.size()==1,"enters SWEEPING right after sibling finishes");
  Drawable d=lyricsGroup.overlay.ink.get(0);
  Canvas cStart=new Canvas();d.draw(cStart);
  check(cStart.texts==0&&cStart.layers==0,"t=0 entrance starts transparent");
  // Mid-sweep (1.5s into 3s sweep): uses saveLayer + SRC_IN + LinearGradient + 3dp shadow at 0.6*255=153.
  tick(lyricsGroup,2750);
  Canvas cSweep=new Canvas();d.draw(cSweep);
  check(cSweep.layers==1&&cSweep.texts==1&&cSweep.rects==1&&cSweep.usedShader
    &&cSweep.lastRectMode instanceof android.graphics.PorterDuffXfermode xf&&xf.mode==android.graphics.PorterDuff.Mode.SRC_IN
    &&(cSweep.shadowColor>>>24)==153&&cSweep.shadowRadius==6f&&cSweep.layerAlpha>=253&&cSweep.depth==0,
    "1.5s sweep uses masked gradient layer with 3dp shadow");
  float midShaderTx=cSweep.shaderTx;
  tick(lyricsGroup,3750);
  Canvas cLateSweep=new Canvas();d.draw(cLateSweep);
  check(cLateSweep.usedShader&&cLateSweep.shaderTx>midShaderTx,"sweep gradient translates left-to-right");
  // Mid-decay (4.0s into 5s active phase): uniform fill decays between white and baseColor, shadow decays to ~77.
  tick(lyricsGroup,5250);
  Canvas cDecay=new Canvas();d.draw(cDecay);
  check(cDecay.layers==1&&!cDecay.usedShader&&(cDecay.fillColor>>>24)>115&&(cDecay.fillColor>>>24)<255
    &&(cDecay.shadowColor>>>24)>=74&&(cDecay.shadowColor>>>24)<=79,"4s decay fades highlight and shadow in parallel");
  // At 5.0s (t=6250): settles seamlessly into STEADY (zero saveLayer, zero shadow, baseColor 115, zero callbacks!).
  tick(lyricsGroup,6250);
  check(lyricsGroup.overlay.ink.size()==1&&lyricsGroup.jobs.isEmpty(),"5s settles into STEADY with zero frame callbacks");
  Canvas cSteady=new Canvas();d.draw(cSteady);
  check(cSteady.layers==0&&cSteady.rects==0&&cSteady.texts==1&&"唱歌".equals(cSteady.last)
    &&cSteady.alpha==115&&cSteady.shadowRadius==0f&&cSteady.lastScaleX==1f,"STEADY renders crisp base glyph directly");
  // Lyrics controls auto-hide (alpha=0) pauses cleanly and re-appearing stays STEADY without sweep replay.
  lyricsGroup.alpha=0f;SystemClock.now=6400;lyricsSlot.onPreDraw();
  empty(lyricsGroup,"faded-out controls clear overlay with zero callbacks");
  lyricsGroup.alpha=1f;SystemClock.now=6600;lyricsSlot.onPreDraw();
  check(lyricsGroup.overlay.ink.size()==1&&lyricsGroup.jobs.isEmpty(),"re-shown controls return directly to STEADY");
  // Switching from Lyrics page to Now Playing cover page shares the session without replaying the 3s sweep.
  ViewGroup coverGroup=new ViewGroup();coverGroup.w=280;coverGroup.h=28;
  View coverBadge=new View();coverBadge.id=50;coverBadge.vis=View.INVISIBLE;coverBadge.y=2;coverBadge.h=24;
  coverGroup.add(coverBadge);
  SingBadgeSlot coverSlot=new SingBadgeSlot(coverBadge,text,"唱歌",()->timer,shared,pkg);
  lyricsGroup.vis=View.INVISIBLE;lyricsSlot.onPreDraw();
  SystemClock.now=6800;coverSlot.refresh();
  check(coverGroup.overlay.ink.size()==1&&coverGroup.jobs.isEmpty(),"cover page inherits STEADY without sweep replay");
  // Detaching all slots during OFF -> ON must start a fresh opening sweep when reattached.
  lyricsSlot.onViewDetachedFromWindow(lyricsBadge);
  coverSlot.onViewDetachedFromWindow(coverBadge);
  SingBadgeState.INSTANCE.enabled=false;SingBadgeState.INSTANCE.avoid=false;SingBadgeState.INSTANCE.seq=11;
  SystemClock.now=6900;
  SingBadgeState.INSTANCE.enabled=true;SingBadgeState.INSTANCE.avoid=true;SingBadgeState.INSTANCE.seq=12;
  coverSlot.onViewAttachedToWindow(coverBadge);
  check(shared.phase()==SingBadgeTransitionStateMachine.Phase.SWEEPING&&coverGroup.jobs.size()==1,
    "detached OFF->ON restarts fresh sweep on reattach");
  tick(coverGroup,11900);
  check(shared.phase()==SingBadgeTransitionStateMachine.Phase.STEADY&&coverGroup.jobs.isEmpty(),
    "fresh session converges back to STEADY");
  // Turning Sing OFF: 250ms shrink (1.0 -> 0.9) + fade -> completeExit notifies quality restore immediately.
  SingBadgeState.INSTANCE.enabled=false;SingBadgeState.INSTANCE.avoid=true;SingBadgeState.INSTANCE.seq=13;
  SystemClock.now=12000;coverSlot.refresh();
  check(coverGroup.overlay.ink.size()==1&&coverGroup.jobs.size()==1&&SingBadgeState.INSTANCE.completedExitSeq==-1,"starts 250ms exit");
  tick(coverGroup,12125);
  Canvas cExitMid=new Canvas();coverGroup.overlay.ink.get(0).draw(cExitMid);
  check(cExitMid.layers==0&&cExitMid.alpha>45&&cExitMid.alpha<70&&cExitMid.lastScaleX<0.96f&&cExitMid.lastScaleX>0.9f,
    "125ms exit shrinks toward 0.9 and fades smoothly");
  tick(coverGroup,12250);
  empty(coverGroup,"250ms exit clears overlay and callbacks");
  check(SingBadgeState.INSTANCE.completedExitSeq==13,"250ms exit signals completeExit for immediate quality restore");
  // Plain AAC (no visible sibling quality badge) skips YIELDING and starts SWEEPING immediately.
  SingBadgeState.INSTANCE.enabled=true;SingBadgeState.INSTANCE.avoid=true;SingBadgeState.INSTANCE.seq=14;
  SystemClock.now=13000;coverSlot.refresh();
  check(coverGroup.overlay.ink.size()==1&&coverGroup.jobs.size()==1,"plain AAC starts SWEEPING immediately");
  // Reduced motion snaps straight to STEADY on ON and immediately completes exit on OFF.
  ValueAnimator.animations=false;
  SystemClock.now=13050;coverSlot.refresh();
  check(coverGroup.overlay.ink.size()==1&&coverGroup.jobs.isEmpty(),"reduced motion snaps to STEADY with zero callbacks");
  SingBadgeState.INSTANCE.enabled=false;SingBadgeState.INSTANCE.avoid=true;SingBadgeState.INSTANCE.seq=15;
  SystemClock.now=13100;coverSlot.refresh();
  empty(coverGroup,"reduced motion exits immediately");
  check(SingBadgeState.INSTANCE.completedExitSeq==15,"reduced motion calls completeExit immediately");
  ValueAnimator.animations=true;
  lyricsSlot.close();coverSlot.close();
  check(lyricsBadge.ls.isEmpty()&&coverBadge.ls.isEmpty()&&lyricsBadge.tree.draws.isEmpty()&&coverBadge.tree.draws.isEmpty(),
    "iOS badge teardown");
 }
 static void fallbackBadgeLifecycle() throws Throwable {
  ViewGroup group=new ViewGroup();group.w=280;group.h=28; View badge=new View();badge.parent=group;badge.y=2;badge.h=24;
  LyricsControls timer=new LyricsControls(); TextView text=new TextView();
  SingBadgeState.INSTANCE.iosTakeover=false;SingBadgeState.INSTANCE.enabled=true;SingBadgeState.INSTANCE.avoid=true;
  SystemClock.now=100;
  SingBadgeSlot label=new SingBadgeSlot(badge,text,"唱歌",()->timer);
  label.refresh(); check(timer.held&&group.jobs.size()==1&&group.overlay.ink.isEmpty(),"fallback native glow owns slot and timer");
  badge.vis=View.INVISIBLE; label.onPreDraw();
  check(!timer.held&&group.overlay.ink.size()==1&&group.jobs.isEmpty(),"fallback settles straight to steady after native glow");
  Canvas c=new Canvas();group.overlay.ink.get(0).draw(c);
  check(c.layers==0&&c.texts==1&&"唱歌".equals(c.last)&&c.alpha==115,"fallback steady draws crisp base glyph");
  badge.vis=View.VISIBLE;label.onPreDraw();check(group.overlay.ink.isEmpty()&&timer.held,"fallback glow clears overlay");
  SingBadgeState.INSTANCE.enabled=false;SingBadgeState.INSTANCE.avoid=false;badge.vis=View.INVISIBLE;label.refresh();
  empty(group,"fallback clean exit");
  label.close();check(badge.ls.isEmpty()&&badge.tree.draws.isEmpty(),"fallback teardown");
 }
 static void mic() throws Throwable {
  android.content.res.Resources.path="HOST_CONTOURS";
  Host host=new Host();boolean[] enabled={false};
  android.os.Handler main=new android.os.Handler();android.os.Looper.current=main.loop;
  SingMicChrome mic=new SingMicChrome(()->enabled[0]);
  PluginRegistration hook=mic.install(Host.class.getClassLoader(),host.hooks,"com.apple.android.music");
  ViewGroup root=new ViewGroup(), pill=new ViewGroup();root.child=pill;pill.parent=root;
  MaskingView v=new MaskingView();v.id=42;v.parent=pill;pill.child=v;v.resize(40,82,null,0,4);
  root.off=new ImageView();root.off.parent=pill;root.off.alpha=1;v.alpha=0;
  SystemClock.now=100;mic.bind(root);mic.bind(root);host.render(v,true);
  check(root.ls.size()==1&&root.jobs.isEmpty(),"disabled and coalesced binding");
  enabled[0]=true;SystemClock.now=120;mic.requestRefresh(main);host.render(v,true);empty(root,"waiting for positive alpha");
  v.alpha=.01f;root.off.alpha=.99f;draw(root,130);Canvas first=host.render(v,false);
  near(first.ink.get(0).sx(),1,"entry starts at first visible frame during crossfade");
  check(first.paths==4&&first.ink.get(0).p().moves==3&&first.ink.get(0).p().fill==android.graphics.Path.FillType.EVEN_ODD,
    "one compound body and three separate stars");
  near(first.ink.get(0).x(),2,"centered intrinsic");near(first.ink.get(0).y(),42,"bottom padding");
  for(int i=0;i<120;i++)root.tree.predraw();
  check(root.jobs.size()==1,"one callback through repeated observations");
  host.render(new MaskingView(),true);
  for(long t=380;t<=1380;t+=250){
   draw(root,t);check(root.jobs.size()==1,"one frame");
   Canvas pulse=host.render(v,false);
   if(t==380){
    check(root.off.alpha>0&&pulse.ink.get(0).sx()>1.1f,"mic-only entry pulse during native crossfade");
    root.off.alpha=0;v.alpha=1;
    near(pulse.ink.get(0).mapX(18,18),20,"body pivot");
    near(pulse.ink.get(1).mapX(12.069f,12.499f),14.069f,"no parent breath during entry");
   }
   if(t==880){
    check(pulse.paths==4,"only visible entry contours");
    check(pulse.ink.get(1).p()==first.ink.get(2).p()&&pulse.ink.get(1).sx()>1.9f,"departing right");
    check(pulse.ink.get(2).p()==first.ink.get(1).p()&&pulse.ink.get(3).p()==first.ink.get(3).p(),
      "incoming left and bottom reuse original paths");
   }
   if(t==1130)check(pulse.paths==4&&pulse.ink.get(0).sx()==1,"loop replaces entry");
  }
  v.resize(70,202,54,10,8);
  Canvas active=host.render(v,false);var body=active.ink.get(0);
  check(active.paths==4&&body.p()==first.ink.get(0).p()&&body.alpha()==255,"reused paths, full cutout");
  float scale=SingMicStateMachine.breath(250)*1.5f;
  near(body.sx(),scale,"breathing");near(body.x()+18*scale,37,"padded drag anchor");
  near(body.y()+18*scale,167,"bottom drag anchor");
  int i=1;
  for(var star:SingMicStateMachine.Star.values()){
   var pose=star.loop(250);var ink=active.ink.get(i++);
   near(ink.mapX(star.x,star.y),body.x()+scale*pose.x(),"star x");
   near(ink.mapY(star.x,star.y),body.y()+scale*pose.y(),"star y");
   near(ink.angle(),star==SingMicStateMachine.Star.BOTTOM?-1.25f:0,"mirrored rotation");
   near(ink.sx(),scale*pose.scale(),"inherited scale");
   check(ink.alpha()==Math.round(pose.opacity()*255)&&ink.p().moves==1&&ink.p().cubics>0,"star fade and path");
  }
  draw(root,2630);near(host.render(v,false).ink.get(0).sx(),1.5f*1.15f,"loop peak without playback events");
  draw(root,32630);near(host.render(v,false).ink.get(0).sx(),1.5f*1.15f,"long playback pause keeps phase");
  root.focus(false);empty(root,"focus loss cancels immediately");host.render(v,true);
  for(int k=0;k<200;k++)root.tree.predraw();empty(root,"no passive polling");
  SystemClock.now=35630;root.focus(true);
  near(host.render(v,false).ink.get(0).sx(),1.5f*1.15f,"focus return resumes loop without entry");
  v.resize(40,82,null,0,4);
  var bg=v.bg;
  for(int k=0;k<16;k++){
   long t=36000+k*500;draw(root,t);
   switch(k){
    case 0:ValueAnimator.animations=false;break;
    case 1:v.alpha=0;break;
    case 2:pill.alpha=0;break;
    case 3:v.vis=View.GONE;break;
    case 4:root.focus(false);break;
    case 5:v.emptyClip=true;break;
    case 6:v.layer=0;break;
    case 7:v.windowVis=View.INVISIBLE;break;
    case 8:v.parent=new ViewGroup();break;
    case 9:root.attach(false);break;
    case 10:v.attach(false);empty(root,"mask detach cancels before draw");break;
    case 11:v.bg=null;break;
    case 12:v.mask.setBounds(0,0,0,0);break;
    case 13:v.w=0;break;
    case 14:v.h=0;break;
    case 15:v.focus=false;break;
   }
   host.render(v,true);empty(root,"stop "+k);
   root.tree.predraw();empty(root,"stay idle "+k);
   SystemClock.now=t+250;
   ValueAnimator.animations=true;v.alpha=pill.alpha=1;v.vis=v.windowVis=View.VISIBLE;v.emptyClip=false;v.layer=2;
   v.bg=bg;v.parent=pill;v.focus=true;v.resize(40,82,null,0,4);
   if(k==4)root.focus(true);
   if(k==9){check(root.tree.draws.isEmpty()&&root.tree.focuses.isEmpty(),"detach listeners");root.attach(true);}
   if(k==10)v.attach(true);
   root.tree.predraw();check(root.jobs.size()==1,"single resumed frame "+k);
   near(host.render(v,false).ink.get(0).sx(),SingMicStateMachine.breath(t+250-1130),"preserved loop "+k);
  }
  MaskingView replacement=new MaskingView();replacement.id=42;replacement.parent=pill;pill.child=replacement;
  replacement.resize(36,36,null,0,0);root.tree.predraw();host.render(v,true);
  check(v.ls.isEmpty()&&root.jobs.size()==1,"replacement releases old mask and takes ownership");
  near(host.render(replacement,false).ink.get(0).sx(),SingMicStateMachine.breath(SystemClock.now-1130),"replacement clock");
  root.attach(false);empty(root,"lyrics closed");
  ViewGroup page=new ViewGroup();MaskingView other=new MaskingView();other.id=42;other.parent=page;page.child=other;
  other.resize(36,36,null,0,0);SystemClock.now=47630;mic.bind(page);
  near(host.render(other,false).ink.get(0).sx(),1.15f,"new lyrics page resumes same session");
  page.attach(false);empty(page,"new page detached");
  enabled[0]=false;mic.requestRefresh(main);enabled[0]=true;mic.requestRefresh(main);
  SystemClock.now=50000;root.attach(true);draw(root,50250);
  check(host.render(replacement,false).ink.get(0).sx()>1.15f,"hidden disable starts fresh opening on reopen");
  int invalidations=replacement.invalidations;root.off.alpha=.5f;replacement.alpha=.5f;
  enabled[0]=false;mic.requestRefresh(main);empty(root,"OFF hands back immediately");host.render(replacement,true);
  check(replacement.invalidations>invalidations&&main.jobs.isEmpty(),"OFF invalidates synchronously for native fade");
  enabled[0]=true;mic.requestRefresh(main);
  near(host.render(replacement,false).ink.get(0).sx(),1,"visible reactivation starts at native pose");
  draw(root,50500);check(host.render(replacement,false).ink.get(0).sx()>1.15f,"fresh entry during crossfade");
  android.os.Looper.current=null;enabled[0]=false;mic.requestRefresh(main);
  check(main.jobs.size()==1,"worker disable queued");
  android.os.Looper.current=main.loop;enabled[0]=true;mic.requestRefresh(main);
  draw(root,50750);main.jobs.remove(0).run();
  check(host.render(replacement,false).ink.get(0).sx()>1.15f&&root.jobs.size()==1,"rapid toggle consumes reset once");
  Runnable stale=root.jobs.get(0);mic.close();mic.close();stale.run();host.render(replacement,true);
  check(root.ls.isEmpty()&&replacement.ls.isEmpty()&&root.jobs.isEmpty()&&root.tree.draws.isEmpty()&&root.tree.focuses.isEmpty(),"teardown");
  hook.close();host.render(replacement,true);
 }
 static void qualityBadgeAnimator() {
  SingQualityBadgeAnimator qa=new SingQualityBadgeAnimator();
  View badge=new View();badge.vis=View.VISIBLE;badge.alpha=1f;
  boolean[] active={true};
  qa.yieldForSing(badge,()->active[0]);
  ValueAnimator y=ValueAnimator.last;
  check(qa.isYielding(badge)&&y!=null&&y.dur==250L&&y.started,"quality yield uses 250ms animator");
  y.step(.5f);
  check(Math.abs(badge.alpha-.5f)<.01f&&badge.scaleX<.96f&&badge.scaleX>.9f&&badge.scaleX==badge.scaleY,
    "quality yield shrinks toward 0.9 with cubic-bezier fade");
  y.step(1f);
  check(!qa.isYielding(badge)&&badge.vis==View.INVISIBLE&&badge.alpha==0f&&badge.scaleX==1f&&badge.scaleY==1f,
    "quality yield finishes invisible with reset scale");
  // Restore in iOS mode: 0.9 -> 1.0 spring + 1000ms easeInOut fade-in.
  badge.vis=View.VISIBLE;
  qa.restoreAfterSing(badge,true,true);
  ValueAnimator r=ValueAnimator.last;
  check(r!=null&&r.dur==1000L&&badge.alpha==0f&&Math.abs(badge.scaleX-.9f)<1e-5f,"iOS restore starts at 0 alpha, 0.9 scale, 1000ms");
  r.step(.5f);
  check(Math.abs(badge.alpha-.5f)<.01f&&badge.scaleX>.97f&&badge.scaleX<=1.01f,"iOS restore springs scale and eases alpha");
  r.step(1f);
  check(badge.alpha==1f&&badge.scaleX==1f&&badge.scaleY==1f,"iOS restore settles at alpha 1, scale 1");
  // Fallback mode keeps 300ms fade-in without scale shrink.
  qa.restoreAfterSing(badge,true,false);
  ValueAnimator fb=ValueAnimator.last;
  check(fb!=null&&fb.dur==300L&&badge.scaleX==1f,"fallback restore uses 300ms fade without shrink");
  qa.cancelAll();
  check(fb.cancelled,"cancelAll cancels running animators");
 }
 public static void main(String[] args) throws Throwable {
  badgeTakeoverHook();
  qualityBadgeAnimator();
  iosBadgeLifecycle();
  fallbackBadgeLifecycle();
  mic();
  System.out.println(n+" Sing visual-adapter mock host checks passed");
 }
}
"""

def verify(out, classes, cp, javac, run_java, apk=None, aapt2=None):
    root=Path(out)/"sing-visual-mock"
    root.mkdir()
    files=[]
    for key,body in STUBS.items():
        name,_,kind=key.partition("@")
        package,_,short=name.rpartition(".")
        declaration="interface "+short if kind=="i" else "class "+short + (" extends "+kind[2:] if kind.startswith("e ") else "")
        path=root/(name.replace(".","/")+".java")
        path.parent.mkdir(parents=True,exist_ok=True)
        path.write_text(f"package {package}; public {declaration} {{ {body} }}\n",encoding="utf8")
        files.append(path)
    test=root/"SingChromeAdapterChecks.java"
    path_data = "".join("M"+start+"L15,17C12,13 14,15 16,17Z" for start in
                        ("17.684,23.105","19.27,10.106","23.985,17.886","18.593,14.421","12.069,9.724","23.415,8.109"))
    if apk:
        def xml(name):
            return subprocess.check_output([str(aapt2),"dump","xmltree",str(apk),"--file","res/"+name+".xml"],encoding="utf8")
        layout = xml("layout/view_vocal_attenuation").split("common.views.MaskingView",1)[1]
        for attr,value in [("mask_gravity","0x00000051"), ("porterduffxfermode","6"), ("mask","@0x7f080625")]:
            if not re.search(attr+r"\(0x\w+\)="+value+r"\b",layout):
                raise AssertionError("1635 vocal mask contract changed: "+attr)
        path_data = re.search(r'pathData\(0x\w+\)="([MLCZ0-9., ]+)"',xml("drawable/ic_nowplaying_vocal"))[1]
    test.write_text(TEST.replace("HOST_CONTOURS",path_data),encoding="utf8")
    compiled=root/"out";compiled.mkdir()
    argv=["--release","21","-proc:none","-encoding","UTF-8","-cp",os.pathsep.join((str(classes),cp)),"-d",str(compiled),*files,test]
    argfile=root/"compile.args";argfile.write_text("\n".join('"'+str(a).replace("\\","/")+'"' for a in argv),encoding="utf8")
    subprocess.run([javac,"@"+str(argfile)],check=True)
    run_java(["-cp",os.pathsep.join((str(compiled),str(classes),cp)),"com.excent.audioenhancer.SingChromeAdapterChecks"],"sing-ui-mock")
