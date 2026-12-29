"""Run the compiled production badge/slider adapters on a deterministic mock Android view tree.
No artwork, host APK, Android device, timing measurement, or pixel-identical claim is involved.
"""
from pathlib import Path
import os
import subprocess

# Minimal ABI-faithful stand-ins only for the public view calls exercised by these two adapters.
STUBS = {
"android.os.SystemClock": "public static long now; public static long uptimeMillis(){return now;}",
"android.animation.ValueAnimator": "public static boolean animations=true; public static boolean areAnimatorsEnabled(){return animations;}",
"android.util.DisplayMetrics": "public float density=1;",
"android.content.res.Resources": "public android.util.DisplayMetrics getDisplayMetrics(){return new android.util.DisplayMetrics();}",
"android.graphics.Color": "public static int argb(int a,int r,int g,int b){return a<<24|r<<16|g<<8|b;}",
"android.graphics.ColorFilter": "", "android.graphics.Typeface": "",
"android.graphics.Path": "public void moveTo(float x,float y){} public void quadTo(float a,float b,float x,float y){} public void close(){}",
"android.graphics.Rect": """public int left,top,right,bottom; public int width(){return right-left;} public int height(){return bottom-top;}
public float exactCenterX(){return .5f*(right+left);} public float exactCenterY(){return .5f*(bottom+top);}
public boolean isEmpty(){return width()<=0||height()<=0;}""",
"android.graphics.RectF": """public float left,top,right,bottom; public void set(float a,float b,float c,float d){left=a;top=b;right=c;bottom=d;}
public void set(Rect r){set(r.left,r.top,r.right,r.bottom);} public float width(){return right-left;} public float height(){return bottom-top;}
public void offset(float x,float y){left+=x;right+=x;top+=y;bottom+=y;}""",
"android.graphics.Matrix": "public boolean mapRect(RectF r){return true;}",
"android.graphics.Paint": """public enum Align{LEFT,CENTER,RIGHT} public int alpha; public Paint(int flags){}
public Typeface setTypeface(Typeface t){return t;} public void setTextSize(float f){} public void setColor(int c){alpha=c>>>24;}
public void setAlpha(int a){alpha=a;} public void setTextAlign(Align a){} public float measureText(String s){return s.length()*12;}
public float ascent(){return -11;} public float descent(){return 3;} public ColorFilter setColorFilter(ColorFilter f){return f;}""",
"android.graphics.Canvas": """public int paths,texts,alpha; public String last; public int save(){return 1;}
public void translate(float x,float y){} public void scale(float x,float y){} public void restoreToCount(int n){}
public void drawPath(Path p,Paint a){paths++;} public void drawText(String s,float x,float y,Paint p){last=s;alpha=p.alpha;texts++;}""",
"android.graphics.drawable.Drawable": """public final android.graphics.Rect r=new android.graphics.Rect();
public android.graphics.Rect getBounds(){return r;} public void setBounds(int a,int b,int c,int d){r.left=a;r.top=b;r.right=c;r.bottom=d;}
public void invalidateSelf(){} public void draw(android.graphics.Canvas c){} public void setAlpha(int a){}
public void setColorFilter(android.graphics.ColorFilter f){} public int getOpacity(){return -3;}""",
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
public interface OnAttachStateChangeListener {void onViewAttachedToWindow(View v); void onViewDetachedFromWindow(View v);}
public ViewParent parent; public boolean attached=true,focus=true,enabled=true; public int vis,windowVis,x,y,w=32,h=32; public float alpha=1;
public ViewGroupOverlay overlay=new ViewGroupOverlay(); public final ViewTreeObserver tree=new ViewTreeObserver();
public final java.util.List<OnAttachStateChangeListener> ls=new java.util.ArrayList<>(); public final java.util.List<Runnable> jobs=new java.util.ArrayList<>();
public void addOnAttachStateChangeListener(OnAttachStateChangeListener l){ls.add(l);} public void removeOnAttachStateChangeListener(OnAttachStateChangeListener l){ls.remove(l);}
public void attach(boolean b){attached=b;for(var a:java.util.List.copyOf(ls))if(b)a.onViewAttachedToWindow(this);else a.onViewDetachedFromWindow(this);}
public void focus(boolean b){focus=b;for(var a:java.util.List.copyOf(tree.focuses))a.onWindowFocusChanged(b);}
public ViewTreeObserver getViewTreeObserver(){return tree;} public boolean isAttachedToWindow(){return attached;} public boolean hasWindowFocus(){return focus;}
public int getVisibility(){return vis;} public int getWindowVisibility(){return windowVis;} public boolean isShown(){return vis==0&&attached&&(parent==null||((View)parent).isShown());}
public boolean isEnabled(){return enabled;} public float getAlpha(){return alpha;} public ViewParent getParent(){return parent;}
public int getLeft(){return x;} public int getTop(){return y;} public int getBottom(){return y+h;} public int getWidth(){return w;} public int getHeight(){return h;}
public int getPaddingLeft(){return 0;} public int getPaddingRight(){return 0;} public int getPaddingTop(){return 0;} public int getPaddingBottom(){return 0;}
public int getScrollX(){return 0;} public int getScrollY(){return 0;} public void getLocationInWindow(int[] v){v[0]=x;v[1]=y;}
public android.content.res.Resources getResources(){return new android.content.res.Resources();}
public ViewOverlay getOverlay(){return overlay;} public void invalidate(){}
public void postOnAnimationDelayed(Runnable r,long ms){jobs.add(r);} public boolean postDelayed(Runnable r,long ms){return jobs.add(r);}
public boolean removeCallbacks(Runnable r){return jobs.removeIf(job->job==r);}""",
"android.view.ViewGroup@e View implements ViewParent": "public ViewGroupOverlay getOverlay(){return overlay;}",
"android.widget.ImageView@e android.view.View": """public android.graphics.drawable.Drawable icon;
 public android.graphics.drawable.Drawable getDrawable(){return icon;} public android.graphics.Matrix getImageMatrix(){return new android.graphics.Matrix();}""",
"android.widget.TextView@e android.view.View": "public float getTextSize(){return 16;} public android.graphics.Typeface getTypeface(){return null;}",
"com.excent.audioenhancer.SingBadgeState": """public static final SingBadgeState INSTANCE=new SingBadgeState(); public boolean enabled,avoid;
public boolean isSingEnabled(){return enabled;} public boolean isSingBadgeAvoidanceActive(){return avoid;}
public void nativeGlow(Object t,boolean b){}""",
"com.excent.audioenhancer.LyricsControls": "public boolean held; public void singGlow(android.view.View v,boolean b){held=b;}",
}
TEST = r"""
package com.excent.audioenhancer;
import android.view.*; import android.widget.*; import android.graphics.Canvas; import android.os.SystemClock;
import android.animation.ValueAnimator; import android.graphics.drawable.Drawable;
import com.excent.audioenhancer.ui.chrome.SingSliderGlints;
public class SingChromeAdapterChecks {
 static int n; static void check(boolean c,String s){n++;if(!c)throw new AssertionError(s);}
 static void empty(View v,String s){check(v.overlay.ink.isEmpty()&&v.jobs.isEmpty(),s);}
 static void draw(View glyph,long time){SystemClock.now=time;for(var j:java.util.List.copyOf(glyph.jobs)){glyph.jobs.remove(j);j.run();}glyph.tree.predraw();}
 public static void main(String[] args){
  ViewGroup group=new ViewGroup();group.w=280; View badge=new View();badge.parent=group;badge.y=19;badge.h=24;
  LyricsControls timer=new LyricsControls(); TextView text=new TextView();
  SingBadgeSlot label=new SingBadgeSlot(badge,text,"唱歌",()->timer); SingBadgeState.INSTANCE.enabled=true;SingBadgeState.INSTANCE.avoid=true;
  label.refresh(); check(timer.held&&group.jobs.size()==1&&group.overlay.ink.isEmpty(),"native glow owns slot and timer");
  badge.vis=View.INVISIBLE; label.onPreDraw();check(!timer.held&&group.jobs.isEmpty()&&group.overlay.ink.size()==1,"dim without callbacks");
  Drawable dim=group.overlay.ink.get(0); Canvas c=new Canvas();dim.draw(c);
  check(c.paths==0&&c.texts==1&&"唱歌".equals(c.last)&&c.alpha==142,"dim badge is exactly the stationary label");
  for(int i=0;i<500;i++)label.onPreDraw();check(group.overlay.ink.get(0)==dim&&group.jobs.isEmpty(),"no badge loop or respawn");
  SingBadgeState.INSTANCE.enabled=false;SingBadgeState.INSTANCE.avoid=false;label.refresh();empty(group,"release badge to current native owner");
  label.close();check(badge.ls.isEmpty()&&badge.tree.draws.isEmpty(),"badge teardown");
  long[] frames={0};boolean[] sing={false};var glints=new SingSliderGlints(()->sing[0],()->frames[0]);
  ViewGroup ctrl=new ViewGroup();View g=new View();g.parent=ctrl;g.w=72;g.h=156;
  ImageView off=new ImageView();off.parent=ctrl;off.vis=View.INVISIBLE;off.x=20;off.y=110;off.icon=new Drawable();off.icon.setBounds(0,0,32,32);
  glints.bind(ctrl,g,off);glints.bind(ctrl,g,off);check(g.ls.size()==1&&g.tree.draws.isEmpty(),"no idle draw listener, no duplicate registration");
  sing[0]=true;glints.stateChanged();draw(g,100);empty(g,"first observation cannot animate");
  frames[0]+=200;draw(g,130);check(g.jobs.size()==1&&g.overlay.ink.size()==1,"one frame callback and one decorative drawable");
  Drawable ink=g.overlay.ink.get(0);check(ink.getBounds().left==20&&ink.getBounds().top==110,"uses the icon's measured rect, not slider centre");
  off.vis=View.GONE;frames[0]++;draw(g,160);empty(g,"GONE off sibling with stale rect must not anchor glints on tall slider");
  off.vis=View.INVISIBLE;frames[0]++;draw(g,190);check(g.overlay.ink.size()==1,"INVISIBLE measured off sibling resumes anchoring");
  frames[0]+=512;draw(g,430);Canvas a=new Canvas();ink.draw(a);check(a.paths==2&&a.texts==0,"a local two-tone sparkle, not a second label or microphone");
  for(int i=0;i<30;i++)g.tree.predraw();check(g.jobs.size()==1&&g.overlay.ink.get(0)==ink,"host redraws don't duplicate a job or decoration");
  draw(g,751);empty(g,"pause: no callback and host artwork untouched");
  frames[0]++;draw(g,800);check(g.overlay.ink.size()==1,"host redraw resumes");
  ValueAnimator.animations=false;draw(g,810);empty(g,"reduced motion");ValueAnimator.animations=true;
  frames[0]+=100;draw(g,825);empty(g,"reenable does not inherit old progress");frames[0]++;draw(g,850);
  g.focus(false);empty(g,"lost focus cancels");g.focus(true);draw(g,870);frames[0]++;draw(g,880);
  ctrl.alpha=0;draw(g,900);empty(g,"zero-alpha parent cancels");ctrl.alpha=1;draw(g,920);frames[0]++;draw(g,940);
  g.parent=new ViewGroup();draw(g,950);empty(g,"reparented former glyph cannot paint on an unrelated control");g.parent=ctrl;
  g.attach(false);empty(g,"detach removes decoration and tick");check(g.tree.draws.isEmpty()&&g.tree.focuses.isEmpty(),"detach removes tree callbacks");
  g.attach(true);draw(g,960);empty(g,"reattach needs fresh progress");frames[0]++;draw(g,980);
  var staleAttach=g.ls.get(0); var staleTree=g.tree.draws.get(0);
  View unknown=new View();unknown.parent=ctrl;unknown.w=75;unknown.h=156;glints.bind(ctrl,unknown,null);
  check(g.ls.isEmpty()&&g.tree.draws.isEmpty(),"replacement disposes old binding");empty(g,"old binding not drawn after replacement");
  staleAttach.onViewAttachedToWindow(g);staleTree.onPreDraw();check(g.tree.draws.isEmpty()&&g.jobs.isEmpty()&&g.overlay.ink.isEmpty(),"retired callback snapshot cannot re-arm its old glyph");
  draw(unknown,990);frames[0]++;draw(unknown,1000);empty(unknown,"never guess glyph location on unknown tall container");
  unknown.w=unknown.h=32;frames[0]++;draw(unknown,1020);check(unknown.overlay.ink.size()==1,"known icon-sized live mask without off sibling");
  sing[0]=false;glints.stateChanged();empty(unknown,"disable cancels synchronously");check(unknown.tree.draws.isEmpty(),"disable stops watching tree");
  glints.bind(ctrl,null,null);check(unknown.ls.isEmpty(),"missing active glyph explicitly discards earlier binding");
  glints.close();glints.close();check(unknown.ls.isEmpty()&&unknown.tree.focuses.isEmpty(),"idempotent full uninstall");
  System.out.println(n+" Sing visual-adapter mock host checks passed");
 }
}
"""

def verify(out, classes, cp, javac, run_java):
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
    test.write_text(TEST,encoding="utf8")
    compiled=root/"out";compiled.mkdir()
    argv=["--release","21","-proc:none","-encoding","UTF-8","-cp",os.pathsep.join((str(classes),cp)),"-d",str(compiled),*files,test]
    argfile=root/"compile.args";argfile.write_text("\n".join('"'+str(a).replace("\\","/")+'"' for a in argv),encoding="utf8")
    subprocess.run([javac,"@"+str(argfile)],check=True)
    run_java(["-cp",os.pathsep.join((str(compiled),str(classes),cp)),"com.excent.audioenhancer.SingChromeAdapterChecks"],"sing-ui-mock")
