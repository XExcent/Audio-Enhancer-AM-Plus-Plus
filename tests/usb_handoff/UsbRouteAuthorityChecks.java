package com.excent.audioenhancer;

import android.app.Application;
import android.hardware.usb.UsbDevice;
import android.media.*;
import android.os.Build;
import dev.amenhancer.plugin.api.*;
import java.io.File;
import java.lang.reflect.*;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import static moe.ouom.neriplayer.core.player.usb.transport.UsbExclusiveNativeBridge.INSTANCE;

/** Deterministic cross-mode arbiter regression. No media data other than 16 zero bytes. */
public final class UsbRouteAuthorityChecks {
    private static int checks;
    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        checks++;
        System.out.println("PASS " + label);
    }
    private static Object field(Object target,String name) throws Exception {
        Field f=target.getClass().getDeclaredField(name);f.setAccessible(true);return f.get(target);
    }
    private static void await(BooleanSupplier ready,String label) throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while(!ready.getAsBoolean()&&System.nanoTime()<end){android.os.Handler.drainPosted();Thread.sleep(5);}
        android.os.Handler.drainPosted();
        check(ready.getAsBoolean(),label);
    }
    private record Registration(Executable method,Object hook,int priority){}
    static final class Hooks {
        final List<Registration> live=new CopyOnWriteArrayList<>();
        boolean scopeActive=true, scopeClosed;
        boolean failOneHotClose;
        final PluginHooks api=(PluginHooks)Proxy.newProxyInstance(PluginHooks.class.getClassLoader(),
            new Class<?>[]{PluginHooks.class},(o,m,a)->{
                if(scopeClosed) throw new IllegalStateException("Plugin has stopped");
                if(m.getName().equals("deoptimize"))return false;
                int priority=a.length>2 && a[1] instanceof Integer ? (int)a[1] : PluginHooks.PRIORITY_DEFAULT;
                var entry=new Registration((Executable)a[0],a[a.length-1],priority);
                live.add(entry);
                return (PluginRegistration)()->{
                    if (failOneHotClose && entry.method.getName().equals("write")
                            && entry.priority==PluginHooks.PRIORITY_HIGHEST) {
                        failOneHotClose=false;
                        throw new UnsatisfiedLinkError("synthetic hot deregistration uncertain");
                    }
                    live.remove(entry);
                };
            });
        PluginInterceptor interceptor(Method method,boolean highest){
            if (!scopeActive || scopeClosed) return PluginChain::proceed;
            return live.stream().filter(r->r.method.equals(method)&&r.hook instanceof PluginInterceptor
                    && (highest ? r.priority==PluginHooks.PRIORITY_HIGHEST : r.priority!=PluginHooks.PRIORITY_HIGHEST))
                    .map(r->(PluginInterceptor)r.hook).findFirst().orElseThrow();
        }
        void releaseObservers(AudioTrack t,Method method,Throwable error){
            // Honor actual after callback with normal outcome, including a
            // downstream early return. The engine must check track poststate.
            if (!scopeActive || scopeClosed) return;
            for(var r:List.copyOf(live))if(r.method.equals(method)&&r.hook instanceof PluginObserver obs)
                try{obs.after(new PluginObservation(method,t,new Object[0],null,error));}
                catch(Exception e){throw new AssertionError(e);}
        }
        long hotWrites(){return live.stream().filter(r->r.method.getName().equals("write")
                && r.priority==PluginHooks.PRIORITY_HIGHEST).count();}
    }
    private interface Body { Object run() throws Throwable; }
    private static Object call(PluginInterceptor interceptor,Method method,AudioTrack track,Object[] args,Body body) throws Throwable {
        return interceptor.intercept(new PluginChain(){
            @Override public Executable getExecutable(){return method;}
            @Override public Object getThisObject(){return track;}
            @Override public Object[] getArgs(){return args;}
            @Override public Object getArg(int i){return args[i];}
            @Override public Object proceed() throws Throwable{return body.run();}
            @Override public Object proceed(Object[] replacement) throws Throwable{return body.run();}
        });
    }
    private static AudioTrack make(AudioRouteAuthority auth){
        auth.beginCreation();
        AudioTrack t=new AudioTrack();t.playState=1;
        auth.finishCreation(t,null);return t;
    }
    private static int gateWrite(Hooks hooks,Method write,AudioTrack track)throws Throwable{
        ByteBuffer pcm=ByteBuffer.allocateDirect(16);
        int result=(int)call(hooks.interceptor(write,true),write,track,new Object[]{pcm,16,1},
                ()->{pcm.position(16);return 16;});
        if(result<0 && pcm.position()!=0)throw new AssertionError("denied write consumed data");
        return result;
    }
    private static final Settings NATIVE=Settings.defaults();
    private static final Settings DIRECT=NATIVE.withSwitch(Settings.Feature.USB,true)
            .withSwitch(Settings.Feature.USB_EXCLUSIVE,true);
    private static final Settings MIXER=NATIVE.withSwitch(Settings.Feature.USB,true)
            .withSwitch(Settings.Feature.BIT_PERFECT,true);
    // Actual QualityPlugin entry points; PREPARING logical hooks are no-ops
    // just like AM++ 1.7.4. Do not call the authority directly to fake onStart.
    private static void hostStartup() throws Throwable {
        android.os.Handler.deferPosts=true;
        Build.VERSION.SDK_INT=34;
        Method play=AudioTrack.class.getDeclaredMethod("play"),
            release=AudioTrack.class.getDeclaredMethod("release"),
            write=AudioTrack.class.getDeclaredMethod("write",ByteBuffer.class,int.class,int.class);
        enum Startup { BUSY_DEVICE, INCOMPLETE, EARLY_RELEASE, EARLY_RETRY, EARLY_REFRESH, STOPPED }
        for (Startup scenario : Startup.values()) {
            var path=java.nio.file.Files.createTempDirectory("ae-host-start");
            java.nio.file.Files.write(path.resolve("modules-v2"),DIRECT.encode());
            Application app=new Application();
            // Multiple legitimate observers (Dolby detection and mixer) can
            // register concurrently. Keep exact callback identity.
            app.routeManager=new AudioManager(){
                final Set<AudioDeviceCallback> callbacks=Collections.newSetFromMap(new IdentityHashMap<>());
                @Override public void registerAudioDeviceCallback(AudioDeviceCallback cb,android.os.Handler h){
                    if(!callbacks.add(cb))throw new AssertionError("duplicated observer");
                }
                @Override public void unregisterAudioDeviceCallback(AudioDeviceCallback cb){
                    if(!callbacks.remove(cb))throw new AssertionError("unknown observer");
                }
            };
            app.routeManager.outputs=new AudioDeviceInfo[]{new AudioDeviceInfo(11,101)};
            Hooks hooks=new Hooks();hooks.scopeActive=false;
            List<Runnable> cleanups=new ArrayList<>();
            PluginContext runtime=(PluginContext)Proxy.newProxyInstance(PluginContext.class.getClassLoader(),
                    new Class<?>[]{PluginContext.class},(o,m,a)->switch(m.getName()){
                        case "getApplication"->app;case "getHooks"->hooks.api;
                        case "getHostPackageName"->"com.apple.android.music";
                        case "getHostVersionCode"->1631L;case "getHostVersionName"->"7.1";
                        case "getDataDirectory","getCacheDirectory"->path.toFile();
                        case "getHostClassLoader"->UsbRouteAuthorityChecks.class.getClassLoader();
                        case "onClose"->{cleanups.add((Runnable)a[0]);yield null;}
                        default->null;
                    });
            QualityPlugin plugin=new QualityPlugin();
            try {
                plugin.onLoad(runtime);
                check(plugin.currentSettings().checked(Settings.Feature.USB)
                        && field(plugin,"usb")==null && field(plugin,"routeAuthority")==null
                        && hooks.hotWrites()==0 && app.registerReceiverCalls==0,
                        "AM++ PREPARING saved USB is not a route grant");
                if(scenario == Startup.STOPPED){
                    hooks.scopeClosed=true;
                    for(Runnable cleanup:cleanups)cleanup.run();
                    plugin.onStop();plugin.onStart();
                    check(field(plugin,"usb")==null&&hooks.hotWrites()==0,
                            "host stop before onStart cannot create USB");
                    continue;
                }
                AudioTrack early = new AudioTrack();
                if (scenario == Startup.INCOMPLETE) {
                    early.play();
                    app.routeManager.activeConfigs=Collections.singletonList(null);
                } else if (scenario == Startup.BUSY_DEVICE) {
                    // U3: Cold start with an ambiguous anonymous MEDIA row MUST hold off until a
                    // quiet baseline proves no pre-start local AudioTrack is still actively playing!
                    early.play();
                    app.routeManager.activeConfigs=List.of(new AudioPlaybackConfiguration(AudioAttributes.USAGE_MEDIA));
                } else {
                    // Pre-start local AudioTrack exists but was initially stopped/quiet when onStart ran,
                    // so trustedBaseline is established; later writes from `early` are caught by late-owner gate.
                    early.stop();
                    app.routeManager.activeConfigs=List.of();
                }
                hooks.scopeActive=true;
                plugin.onStart();
                AudioRouteAuthority auth=(AudioRouteAuthority)field(plugin,"routeAuthority");
                AudioOutputController ctl=(AudioOutputController)field(plugin,"usb");
                if (scenario == Startup.BUSY_DEVICE) {
                    check(auth.mode()==AudioRouteAuthority.Mode.NATIVE
                            && auth.phase()!=AudioRouteAuthority.Phase.STABLE
                            && ctl.exclusiveStatus().message.contains("暂停播放"),
                            "U3: cold start with anonymous MEDIA row withholds EXCLUSIVE until quiet baseline");
                    // Once media pauses (quiet baseline proven), EXCLUSIVE commits cleanly.
                    early.release();
                    app.routeManager.activeConfigs=List.of();
                    app.routeManager.playbackCallback.onPlaybackConfigChanged(List.of());
                    await(()->auth.mode()==AudioRouteAuthority.Mode.EXCLUSIVE
                            && auth.phase()==AudioRouteAuthority.Phase.STABLE,
                            "U3: quiet baseline unlocks cold-start EXCLUSIVE");
                    // After continuous local observation is established, another app's anonymous MEDIA row
                    // MUST NOT block subsequent NATIVE -> EXCLUSIVE transitions!
                    ctl.apply(NATIVE);
                    await(()->auth.mode()==AudioRouteAuthority.Mode.NATIVE
                            && auth.phase()==AudioRouteAuthority.Phase.STABLE, "U3: clean return to NATIVE");
                    app.routeManager.activeConfigs=List.of(new AudioPlaybackConfiguration(AudioAttributes.USAGE_MEDIA));
                    ctl.apply(DIRECT);
                    await(()->auth.mode()==AudioRouteAuthority.Mode.EXCLUSIVE
                            && auth.phase()==AudioRouteAuthority.Phase.STABLE,
                            "U3: established local observation permits EXCLUSIVE despite unrelated app MEDIA row");
                } else if (scenario != Startup.INCOMPLETE) {
                    check(app.usb.authorized && auth.mode()==AudioRouteAuthority.Mode.EXCLUSIVE
                            && auth.phase()==AudioRouteAuthority.Phase.STABLE,
                            "quiet cold start establishes trusted baseline and grants EXCLUSIVE "+scenario);
                    early.play(); // Pre-start track later resumes -> late owner discovered on first write
                } else {
                    check(auth!=null&&ctl!=null&&auth.mode()==AudioRouteAuthority.Mode.NATIVE
                            &&auth.phase()!=AudioRouteAuthority.Phase.STABLE,
                            "AM++ onStart rechecks pre-start active output before USB");
                    check((int)call(hooks.interceptor(write,true),write,early,
                                    new Object[]{ByteBuffer.allocateDirect(16),16,1},()->16)
                                    ==AudioTrack.ERROR_DEAD_OBJECT,
                            "unknown pre-start track future writes denied during handoff");
                    app.routeManager.activeConfigs=List.of();
                    android.os.Handler.tickDelayed();
                    check(auth.mode()==AudioRouteAuthority.Mode.NATIVE,
                            "a discovered playing pre-start owner outlives an empty device snapshot");
                    early.release();
                    app.routeManager.playbackCallback.onPlaybackConfigChanged(List.of());
                    await(()->auth.mode()==AudioRouteAuthority.Mode.EXCLUSIVE,"actual active host can grant only after idle observation");
                }
                // Repeating active callback must never open another observer set.
                int before=hooks.live.size();plugin.onStart();
                check(hooks.live.size()==before,"onStart idempotent for active session");
                UsbExclusiveOutput direct=(UsbExclusiveOutput)field(ctl,"exclusive");
                UsbAudioDeviceController physical=direct.deviceAuthority();
                var lane=(ScheduledThreadPoolExecutor)field(physical,"lane");
                AudioTrack owned=make(auth);
                var nativeSession=direct.createEligibleSession(new AudioAttributes(),new AudioFormat(),1,false,8192);
                Method register=UsbExclusiveOutput.class.getDeclaredMethod("registerSession",AudioTrack.class,UsbExclusiveOutput.VirtualSession.class);
                register.setAccessible(true);register.invoke(direct,owned,nativeSession);
                call(hooks.interceptor(play,true),play,owned,new Object[0],()->call(hooks.interceptor(play,false),play,owned,new Object[0],()->{owned.play();return null;}));
                lane.submit(()->{}).get(3,TimeUnit.SECONDS);android.os.Handler.drainPosted();
                var stream=physical.owner();check(stream!=null&&stream.handle!=0,"active host owns actual native stream");
                if (scenario == Startup.EARLY_RELEASE || scenario == Startup.EARLY_RETRY
                        || scenario == Startup.EARLY_REFRESH) {
                    check(gateWrite(hooks,write,owned)==16 && gateWrite(hooks,write,early)==-6
                            && gateWrite(hooks,write,owned)==-6, "late platform owner excludes direct traffic "+scenario);
                    android.os.Handler.drainPosted();
                    check(ctl.isDraining() && ctl.exclusiveStatus().message.contains("旧音轨")
                            && android.os.Handler.delayedCount()==1, "visible conflict and one retry in stable mode");
                    app.routeManager.activeConfigs=List.of();
                    app.routeManager.playbackCallback.onPlaybackConfigChanged(List.of());
                    for(int i=0;i<8;i++)android.os.Handler.tickDelayed();
                    check(gateWrite(hooks,write,owned)==-6 && android.os.Handler.delayedCount()==1,
                            "empty device snapshot and retry timeout cannot erase the exact track");
                    if(scenario==Startup.EARLY_RELEASE) {
                        call(hooks.interceptor(release,true),release,early,new Object[0],()->{early.release();return null;});
                    } else {
                        early.release(); // release observer did not run
                        if(scenario==Startup.EARLY_REFRESH)ctl.requestUsbPermission();
                        else android.os.Handler.tickDelayed();
                    }
                    android.os.Handler.drainPosted();
                    check(!ctl.isDraining() && auth.notice()==null && android.os.Handler.delayedCount()==0
                            && gateWrite(hooks,write,owned)==16 && physical.owner()==stream,
                            "actual release restores original USB owner and cancels retry "+scenario);
                }
                // Real AM++ marks scope CLOSED *before* callbacks/onStop.
                INSTANCE.forcedCloseStatus=1;hooks.scopeActive=false;hooks.scopeClosed=true;
                hooks.live.clear();
                for(Runnable cleanup:cleanups)cleanup.run();
                plugin.onStop();
                check(stream.retiring&&!stream.gate.isOpen()&&physical.outputPending()
                        &&!stream.released.get(),"forced host stop retires owned native gate immediately, keeps pending receipt");
                var pulse=ByteBuffer.allocateDirect(16);int[] raw={0};
                call(hooks.interceptor(write,true),write,owned,new Object[]{pulse,16,1},()->{raw[0]++;return 16;});
                check(raw[0]==1,"host CLOSED scope really bypasses plugin guard: no forced-stop no-output guarantee");
                // A legitimate subsequent host release and safe receipt retire
                // actual resources, not a synthetic scope reactivation.
                owned.release();INSTANCE.forcedCloseStatus=2;physical.requestCloseReconcile();
                auth.reconcileReleased();
                await(()->stream.released.get()&&!physical.outputPending(),"forced-stop ownership receipt still consumed");
                android.os.Handler.drainPosted();INSTANCE.forcedCloseStatus=0;
            }finally{
                plugin.onStop();
                java.nio.file.Files.deleteIfExists(path.resolve("modules-v2"));
                java.nio.file.Files.deleteIfExists(path);
            }
        }
        android.os.Handler.deferPosts=false;
    }

    private static void pendingDirect(Hooks hooks,AudioRouteAuthority auth,AudioOutputController controller,
            UsbExclusiveOutput direct,UsbAudioDeviceController physical,Method play,Method write,Method release) throws Throwable {
        var old=make(auth);
        call(hooks.interceptor(play,true),play,old,new Object[0],()->{old.play();old.stop();return null;});
        controller.apply(DIRECT);
        var obsolete=make(auth);
        controller.apply(NATIVE);
        controller.apply(DIRECT);
        var waiting=make(auth);
        var cancelled=make(auth);
        var unsafe=make(auth);unsafe.offloaded=true;
        for(var t:List.of(waiting,cancelled)) {
            call(hooks.interceptor(play,true),play,t,new Object[0],()->{t.play();return null;});
            check(t.plays==0 && gateWrite(hooks,write,t)==-6 && !direct.managesTrack(t),
                    "no platform play, USB or samples before the stopped owner releases");
        }
        Method pause=AudioTrack.class.getDeclaredMethod("pause");
        Method gain=AudioTrack.class.getDeclaredMethod("setVolume",float.class);
        Method stereo=AudioTrack.class.getDeclaredMethod("setStereoVolume",float.class,float.class);
        call(hooks.interceptor(pause,true),pause,cancelled,new Object[0],()->{cancelled.pause();return null;});
        check(cancelled.getPlayState()==1,"deferred pause never reaches a dormant platform sink");
        call(hooks.interceptor(gain,true),gain,cancelled,new Object[]{0.25f},()->0);
        call(hooks.interceptor(stereo,true),stereo,waiting,new Object[]{1f,0f},()->0);
        call(hooks.interceptor(release,true),release,old,new Object[0],()->{old.release();return null;});
        await(()->auth.mode()==AudioRouteAuthority.Mode.EXCLUSIVE,"stopped old owner must actually release");
        check(physical.owner()==null && gateWrite(hooks,write,obsolete)==-6 && gateWrite(hooks,write,unsafe)==-6
                && !direct.managesTrack(unsafe),"no auto-open, stale intent or offload adoption");
        @SuppressWarnings("unchecked") var tracks=(Map<AudioTrack,UsbExclusiveOutput.VirtualSession>)field(direct,"sessions");
        Object[] pcm={ByteBuffer.allocateDirect(16),16,1};
        int consumed=(int)call(hooks.interceptor(write,true),write,cancelled,pcm,()->
                call(hooks.interceptor(write,false),write,cancelled,pcm,()->{throw new AssertionError("raw platform write");}));
        var parked=tracks.get(cancelled);
        check(consumed==16 && parked!=null && parked.gain==0.25f && parked.playState!=3
                && parked.stream==null && physical.owner()==null, "same pending track prefills locally, preserving pause and volume");
        check(gateWrite(hooks,write,waiting)==16 && tracks.get(waiting)!=null
                && tracks.get(waiting).playState==3 && tracks.get(waiting).gain==0f && waiting.plays==0,
                "pending play and stereo mute preserved through the exact handoff");
        call(hooks.interceptor(play,true),play,waiting,new Object[0],()->
                call(hooks.interceptor(play,false),play,waiting,new Object[0],()->{throw new AssertionError("raw platform play");}));
        check(physical.owner()!=null && tracks.get(waiting).stream==physical.owner(),"reused sink opens the controlled USB path");
        INSTANCE.forcedCloseStatus=2; // acknowledge this stream's actual native close
        for(var t:List.of(unsafe,obsolete,cancelled,waiting))
            call(hooks.interceptor(release,true),release,t,new Object[0],()->
                    call(hooks.interceptor(release,false),release,t,new Object[0],()->{t.release();return null;}));
        var idle=make(auth);
        tracks.put(idle,new UsbExclusiveOutput.VirtualSession(48000,2,4,8192));
        controller.apply(NATIVE);
        await(()->auth.mode()==AudioRouteAuthority.Mode.NATIVE,"unplayed direct preload does not pin the retiring engine");
        check(!direct.managesTrack(idle)&&gateWrite(hooks,write,idle)==-6,
                "dormant virtual session removed but platform writes stay revoked");
        call(hooks.interceptor(release,true),release,idle,new Object[0],()->{idle.release();return null;});
        await(()->auth.mode()==AudioRouteAuthority.Mode.NATIVE&&hooks.hotWrites()==0,"all deferred guards retired");
        INSTANCE.forcedCloseStatus=0;
    }

    private static void combined() throws Throwable {
        android.os.Handler.deferPosts=true;
        Build.VERSION.SDK_INT=34;
        Application app=new Application();app.routeManager=new AudioManager();
        app.routeManager.outputs=new AudioDeviceInfo[]{new AudioDeviceInfo(11,101)};
        Hooks hooks=new Hooks();
        PluginContext runtime=(PluginContext)Proxy.newProxyInstance(PluginContext.class.getClassLoader(),
                new Class<?>[]{PluginContext.class},(o,m,a)->switch(m.getName()){
                    case "getApplication"->app;case "getHooks"->hooks.api;
                    default->null;
                });
        AudioRouteAuthority auth=new AudioRouteAuthority(runtime);auth.install();
        AudioOutputController controller=new AudioOutputController(runtime,new UsbExclusiveConfig.Store(new File("authority-fixture-unused")),auth);
        UsbExclusiveOutput direct=(UsbExclusiveOutput)field(controller,"exclusive");
        UsbOutput34 mixer=(UsbOutput34)field(controller,"bitPerfect");
        UsbAudioDeviceController physical=direct.deviceAuthority();
        var lane=(ScheduledThreadPoolExecutor)field(physical,"lane");
        Method play=AudioTrack.class.getDeclaredMethod("play"), release=AudioTrack.class.getDeclaredMethod("release"),
            write=AudioTrack.class.getDeclaredMethod("write",ByteBuffer.class,int.class,int.class);
        try{
            check(auth.mode()==AudioRouteAuthority.Mode.NATIVE&&hooks.hotWrites()==0,"native no hot PCM hooks");
            var stale=make(auth);
            call(hooks.interceptor(play,true),play,stale,new Object[0],()->{stale.play();return null;});
            call(hooks.interceptor(release,true),release,stale,new Object[0],()->{stale.release();return null;});
            try {
                call(hooks.interceptor(play,true),play,stale,new Object[0],()->{throw new IllegalStateException("released");});
                throw new AssertionError("native error swallowed");
            }catch(IllegalStateException expected){check("released".equals(expected.getMessage()),"native play error preserved");}
            var preload=make(auth);
            controller.apply(DIRECT);
            check(auth.mode()==AudioRouteAuthority.Mode.EXCLUSIVE && auth.notice()==null,
                    "stale failed play and never-started native preload do not hold USB");
            call(hooks.interceptor(play,true),play,preload,new Object[0],()->{preload.play();return null;});
            check(preload.plays==0 && gateWrite(hooks,write,preload)==-6 && gateWrite(hooks,write,stale)==-6,
                    "old stopped buffer and released object have no new grant");
            call(hooks.interceptor(release,true),release,preload,new Object[0],()->{preload.release();return null;});
            controller.apply(NATIVE);
            check(hooks.hotWrites()==0,"released stale callback leaves no orphan guard");
            pendingDirect(hooks,auth,controller,direct,physical,play,write,release);
            var normal=make(auth);
            call(hooks.interceptor(play,true),play,normal,new Object[0],()->{normal.play();return null;});
            check(normal.plays==1,"unmodified native play no DAC and no USB");
            // Native -> USB must not assume an empty exclusive map is idle.
            controller.apply(MIXER);
            check(auth.phase()!=AudioRouteAuthority.Phase.STABLE&&auth.mode()==AudioRouteAuthority.Mode.NATIVE,
                    "existing native owner prevents first grant");
            call(hooks.interceptor(release,true),release,normal,new Object[0],()->{normal.release();return null;});
            await(()->auth.mode()==AudioRouteAuthority.Mode.SYSTEM_MIXER,"native release permits initial mixer");

            var A=make(auth);
            call(hooks.interceptor(play,true),play,A,new Object[0],()->{A.play();return null;});
            @SuppressWarnings("unchecked") var tracks=(Map<AudioTrack,Boolean>)field(mixer,"tracks");
            tracks.put(A,false); // equivalent to observed play, not proof of actual release
            controller.apply(DIRECT);
            long originalIntent=auth.generation();
            check(auth.phase()!=AudioRouteAuthority.Phase.STABLE&&auth.mode()==AudioRouteAuthority.Mode.SYSTEM_MIXER,
                    "A system track still owns route");
            var B=make(auth);
            call(hooks.interceptor(play,true),play,B,new Object[0],()->{B.play();return null;});
            ByteBuffer bytes=ByteBuffer.allocateDirect(16);int[] proceed={0};
            Object result=call(hooks.interceptor(write,true),write,B,new Object[]{bytes,16,1},
                    ()->{proceed[0]++;bytes.position(16);return 16;});
            check(B.plays==0&&(int)result==AudioTrack.ERROR_DEAD_OBJECT&&bytes.position()==0&&proceed[0]==0,
                    "R1 B created during handback never plays/writes unowned PCM");
            // R4 both orders: downstream short-circuit after AE entered; an
            // earlier normal short-circuit may skip our interceptor entirely.
            call(hooks.interceptor(release,true),release,A,new Object[0],()->null);
            hooks.releaseObservers(A,release,null);
            check(A.getState()==1&&auth.mode()==AudioRouteAuthority.Mode.SYSTEM_MIXER,
                    "normal return after AE entry is not release");
            hooks.releaseObservers(A,release,null); // earlier shortcut, only after observer was delivered
            check(auth.mode()==AudioRouteAuthority.Mode.SYSTEM_MIXER,
                    "earlier normal shortcut cannot retire initialized A");
            try{
                call(hooks.interceptor(release,true),release,A,new Object[0],()->{throw new IllegalStateException("simulated release failure");});
                throw new AssertionError("expected release exception");
            }catch(IllegalStateException expected){}
            check(auth.mode()==AudioRouteAuthority.Mode.SYSTEM_MIXER,"throwing release still guarded");
            controller.apply(NATIVE);
            check(auth.generation()>originalIntent&&auth.mode()==AudioRouteAuthority.Mode.SYSTEM_MIXER,
                    "new native intent supersedes direct but not resource receipt");
            controller.apply(DIRECT);
            long latest=auth.generation();
            check(latest>originalIntent&&auth.desired()==AudioRouteAuthority.Mode.EXCLUSIVE,
                    "latest intent controls eventual grant");
            call(hooks.interceptor(release,true),release,B,new Object[0],()->{B.release();return null;});
            check(auth.mode()==AudioRouteAuthority.Mode.SYSTEM_MIXER,"B release cannot retire A");
            call(hooks.interceptor(release,true),release,A,new Object[0],()->{A.release();return null;});
            hooks.releaseObservers(A,release,null);
            await(()->auth.mode()==AudioRouteAuthority.Mode.EXCLUSIVE&&auth.phase()==AudioRouteAuthority.Phase.STABLE,
                    "only latest direct request granted after verified A/B release");
            check(auth.generation()==latest,"late release never commits prior intent");
            auth.confirmedRelease(A);hooks.releaseObservers(A,release,null);
            check(auth.generation()==latest&&auth.mode()==AudioRouteAuthority.Mode.EXCLUSIVE,"duplicate receipt idempotent");

            // Exercise a real direct owner + asynchronous exact close receipt,
            // then supersede desired mode twice while it is PENDING.
            var C=make(auth);
            var session=direct.createEligibleSession(new AudioAttributes(),new AudioFormat(),1,false,8192);
            check(session!=null,"authorized direct candidate");
            @SuppressWarnings("unchecked") var virtuals=(Map<AudioTrack,UsbExclusiveOutput.VirtualSession>)field(direct,"sessions");
            virtuals.put(C,session);
            call(hooks.interceptor(play,true),play,C,new Object[0],()->{direct.playSession(session);return null;});
            lane.submit(()->{}).get(3,TimeUnit.SECONDS);
            check(session.stream!=null&&physical.owner()==session.stream,"direct lease acquired only after A release");
            var old=session.stream;
            controller.apply(MIXER);
            check(auth.mode()==AudioRouteAuthority.Mode.EXCLUSIVE,"new mode waits old direct owner");
            INSTANCE.forcedCloseStatus=1;
            // Actual child release interceptor + actual central postcondition.
            call(hooks.interceptor(release,true),release,C,new Object[0],()->
                call(hooks.interceptor(release,false),release,C,new Object[0],()->{C.release();return null;}));
            lane.submit(()->{}).get(3,TimeUnit.SECONDS);
            check(physical.outputPending()&&!old.released.get(),"PENDING exact receipt protects old route");
            controller.apply(NATIVE);
            controller.apply(MIXER);
            long latestReceipt=auth.generation();
            check(auth.mode()==AudioRouteAuthority.Mode.EXCLUSIVE,"superseding request cannot grant while PENDING");
            Thread.sleep(2200);
            check(!old.released.get()&&physical.outputPending(),"long pending keeps lease/FD");
            INSTANCE.forcedCloseStatus=2;
            physical.requestCloseReconcile();
            await(()->old.released.get(),"late exact close receipt consumed");
            await(()->auth.mode()==AudioRouteAuthority.Mode.SYSTEM_MIXER,
                    "late old close reevaluates newest mixer intent");
            check(auth.generation()==latestReceipt,"receipt completion does not resurrect old intent");

            controller.apply(NATIVE);
            await(()->auth.mode()==AudioRouteAuthority.Mode.NATIVE&&auth.phase()==AudioRouteAuthority.Phase.STABLE,"normal route resumes");
            check(hooks.hotWrites()==0,"normal route removes hot gate after all revoked tracks released");

            app.routeManager.activeConfigs=List.of(new AudioPlaybackConfiguration(AudioAttributes.USAGE_MEDIA),
                    new AudioPlaybackConfiguration(AudioAttributes.USAGE_NOTIFICATION));
            controller.apply(DIRECT);
            check(auth.mode()==AudioRouteAuthority.Mode.EXCLUSIVE && auth.phase()==AudioRouteAuthority.Phase.STABLE,
                    "unrelated playback on the device does not own the app's direct output");
            controller.apply(NATIVE);
            var oldNative=make(auth);
            call(hooks.interceptor(play,true),play,oldNative,new Object[0],()->{oldNative.play();return null;});
            oldNative.pause();
            controller.apply(DIRECT);
            for(int i=0;i<9;i++)android.os.Handler.tickDelayed();
            check(auth.mode()==AudioRouteAuthority.Mode.NATIVE && android.os.Handler.delayedCount()==1
                    && controller.exclusiveStatus().message.contains("Apple Music"),
                    "retry stays single and cannot promote a paused real owner");
            oldNative.release(); // no hook, no playback change
            android.os.Handler.tickDelayed();
            check(auth.mode()==AudioRouteAuthority.Mode.EXCLUSIVE && android.os.Handler.delayedCount()==0,
                    "missed release is recovered without an external event");
            controller.apply(NATIVE);
            app.routeManager.activeConfigs=List.of(new AudioPlaybackConfiguration(AudioAttributes.USAGE_NOTIFICATION));
            controller.apply(MIXER);
            check(auth.mode()==AudioRouteAuthority.Mode.SYSTEM_MIXER,"notification cannot strand mixer grant");
            controller.apply(NATIVE);
            app.routeManager.activeConfigs=List.of(new AudioPlaybackConfiguration(AudioAttributes.USAGE_MEDIA));
            controller.apply(MIXER);
            check(auth.phase()!=AudioRouteAuthority.Phase.STABLE && controller.bitPerfectStatus().message.contains("系统媒体"),
                    "shared mixer reports actual media wait");
            controller.apply(NATIVE);
            check(android.os.Handler.delayedCount()==0,"reversing a pending request cancels the retry");

            // Pre-observer active playback cannot be inferred idle from an empty
            // local track list. Public playback state is additional evidence.
            app.routeManager.activeConfigs=Collections.singletonList(null);
            controller.apply(DIRECT);
            check(auth.mode()==AudioRouteAuthority.Mode.NATIVE&&auth.phase()!=AudioRouteAuthority.Phase.STABLE,
                    "unknown already active platform output prevents new grant");
            app.routeManager.activeConfigs=List.of();
            app.routeManager.playbackCallback.onPlaybackConfigChanged(List.of());
            await(()->auth.mode()==AudioRouteAuthority.Mode.EXCLUSIVE,"confirmed idle callback wakes current request");
            controller.apply(NATIVE);
            await(()->auth.mode()==AudioRouteAuthority.Mode.NATIVE,"explicit disable with no live owner");
        }finally{
            INSTANCE.forcedCloseStatus=2;
            controller.close();
            android.os.Handler.drainPosted();
            lane.awaitTermination(6,TimeUnit.SECONDS);
            android.os.Handler.drainPosted();
            android.os.Handler.deferPosts=false;
        }
        check(hooks.hotWrites()==0&&app.routeManager.playbackCallback==null,"shutdown removes guards after proven idle");
    }

    private static void rawPlatformOwnership() throws Throwable {
        android.os.Handler.deferPosts=true;
        Build.VERSION.SDK_INT=34;
        Application app=new Application();app.routeManager=new AudioManager();
        app.usb.enumerated=false;
        Hooks hooks=new Hooks();
        PluginContext runtime=(PluginContext)Proxy.newProxyInstance(PluginContext.class.getClassLoader(),
                new Class<?>[]{PluginContext.class},(o,m,a)->switch(m.getName()){
                    case "getApplication"->app;case "getHooks"->hooks.api;default->null;});
        AudioRouteAuthority auth=new AudioRouteAuthority(runtime);auth.install();
        AudioOutputController ctl=new AudioOutputController(runtime,new UsbExclusiveConfig.Store(new File("authority-fixture-unused")),auth);
        UsbExclusiveOutput direct=(UsbExclusiveOutput)field(ctl,"exclusive");
        UsbAudioDeviceController physical=direct.deviceAuthority();
        var lane=(ScheduledThreadPoolExecutor)field(physical,"lane");
        Method play=AudioTrack.class.getDeclaredMethod("play"),release=AudioTrack.class.getDeclaredMethod("release"),
                write=AudioTrack.class.getDeclaredMethod("write",ByteBuffer.class,int.class,int.class);
        Method register=UsbExclusiveOutput.class.getDeclaredMethod("registerSession",AudioTrack.class,UsbExclusiveOutput.VirtualSession.class);
        register.setAccessible(true);
        try {
            INSTANCE.forcedCloseStatus=0;
            ctl.apply(DIRECT);
            check(auth.mode()==AudioRouteAuthority.Mode.EXCLUSIVE,"exclusive configured while no DAC");
            AudioTrack B=make(auth);
            check(!direct.managesTrack(B)&&direct.createEligibleSession(new AudioAttributes(),new AudioFormat(),1,false,8192)==null,
                    "independent counterexample dormant raw platform track created while no DAC");
            app.usb.enumerated=true;app.routeManager.outputs=new AudioDeviceInfo[]{new AudioDeviceInfo(11,101)};
            AudioTrack A=make(auth);
            var session=direct.createEligibleSession(new AudioAttributes(),new AudioFormat(),1,false,8192);
            check(session!=null,"real direct candidate");
            register.invoke(direct,A,session);
            call(hooks.interceptor(play,true),play,A,new Object[0],()->call(hooks.interceptor(play,false),play,A,new Object[0],()->{A.play();return null;}));
            lane.submit(()->{}).get(3,TimeUnit.SECONDS);android.os.Handler.drainPosted();
            var old=physical.owner();check(old!=null&&old.handle!=0,"actual direct A acquired");
            INSTANCE.forcedCloseStatus=1;
            call(hooks.interceptor(release,true),release,A,new Object[0],()->call(hooks.interceptor(release,false),release,A,new Object[0],()->{A.release();return null;}));
            lane.submit(()->{}).get(3,TimeUnit.SECONDS);android.os.Handler.drainPosted();
            check(physical.outputPending()&&!old.released.get(),"A platform release but native receipt PENDING");
            int[] raw={0};
            call(hooks.interceptor(play,true),play,B,new Object[0],()->call(hooks.interceptor(play,false),play,B,new Object[0],()->{B.play();return null;}));
            var pcm=ByteBuffer.allocateDirect(16);
            Object got=call(hooks.interceptor(write,true),write,B,new Object[]{pcm,16,1},()->call(
                    hooks.interceptor(write,false),write,B,new Object[]{pcm,16,1},()->{raw[0]++;pcm.position(16);return 16;}));
            check(B.plays==0&&raw[0]==0&&(int)got==AudioTrack.ERROR_DEAD_OBJECT&&pcm.position()==0&&physical.outputPending(),
                    "SAME MODE native PENDING cannot grant raw B PCM");
            INSTANCE.forcedCloseStatus=2;physical.requestCloseReconcile();
            await(()->old.released.get()&&!physical.outputPending(),"exact same-mode close receipt allows recovery");
            app.usb.enumerated=false;app.routeManager.outputs=new AudioDeviceInfo[0];
            call(hooks.interceptor(play,true),play,B,new Object[0],()->call(hooks.interceptor(play,false),play,B,new Object[0],()->{B.play();return null;}));
            Object normal=call(hooks.interceptor(write,true),write,B,new Object[]{pcm,16,1},()->call(hooks.interceptor(write,false),write,B,
                    new Object[]{pcm,16,1},()->{raw[0]++;pcm.position(16);return 16;}));
            check(B.plays==1&&(int)normal==16&&raw[0]==1,"ordinary raw platform audio recovers with no DAC/physical owner");
            app.usb.enumerated=true;app.routeManager.outputs=new AudioDeviceInfo[]{new AudioDeviceInfo(11,101)};
            // Test the *physical* atomic admission, not only central kind.
            try{physical.openStream(48000,2,2,UsbExclusiveConfig.defaults());throw new AssertionError("native opened with raw platform lease");}
            catch(UsbAudioDeviceController.Busy expected){}
            check(physical.owner()==null,"raw PLATFORM reservation directly excludes new native open");
            call(hooks.interceptor(release,true),release,B,new Object[0],()->null);
            try{physical.openStream(48000,2,2,UsbExclusiveConfig.defaults());throw new AssertionError("short-circuit retired raw lease");}
            catch(UsbAudioDeviceController.Busy expected){}
            check(physical.owner()==null,"normal-shortcut release retains raw physical reservation");
            call(hooks.interceptor(release,true),release,B,new Object[0],()->call(hooks.interceptor(release,false),release,B,new Object[0],()->{B.release();return null;}));
            AudioTrack C=make(auth);var next=direct.createEligibleSession(new AudioAttributes(),new AudioFormat(),1,false,8192);
            check(next!=null,"new direct candidate after verified raw track release");
            register.invoke(direct,C,next);
            call(hooks.interceptor(play,true),play,C,new Object[0],()->call(hooks.interceptor(play,false),play,C,new Object[0],()->{C.play();return null;}));
            lane.submit(()->{}).get(3,TimeUnit.SECONDS);android.os.Handler.drainPosted();
            check(physical.owner()!=null,"actual direct C may acquire after raw release");
            call(hooks.interceptor(release,true),release,C,new Object[0],()->call(hooks.interceptor(release,false),release,C,new Object[0],()->{C.release();return null;}));
            physical.resetAllStreams();
            await(()->!physical.outputPending(),"physical state idle before admission race");
            for(int round=0;round<8;round++){
                // Real physical reservation transaction, simultaneous raw and
                // native contenders; no grant inferred from a busy snapshot.
                Object ticket=new Object();
                CountDownLatch launch=new CountDownLatch(1);
                var rawClaim=new java.util.concurrent.atomic.AtomicBoolean();
                var nativeClaim=new java.util.concurrent.atomic.AtomicReference<UsbAudioDeviceController.ActiveStream>();
                var fault=new java.util.concurrent.atomic.AtomicReference<Throwable>();
                Thread rawThread=new Thread(()->{try{launch.await();rawClaim.set(physical.reserveRawPlatform(ticket));}
                    catch(Throwable e){fault.set(e);}});
                Thread nativeThread=new Thread(()->{try{launch.await();nativeClaim.set(physical.openStream(48000,2,2,UsbExclusiveConfig.defaults()));}
                    catch(UsbAudioDeviceController.Busy denied){}catch(Throwable e){fault.set(e);}});
                rawThread.start();nativeThread.start();launch.countDown();rawThread.join(3000);nativeThread.join(3000);
                var won=nativeClaim.get();
                check(!rawThread.isAlive()&&!nativeThread.isAlive()&&fault.get()==null&&rawClaim.get()!=(won!=null),
                        "atomic raw/native physical admission race "+round);
                if(rawClaim.get())physical.releaseRawPlatform(ticket);
                if(won!=null)physical.releaseStream(won);
                await(()->!physical.outputPending(),"race owner retired "+round);
            }
        }finally{
            INSTANCE.forcedCloseStatus=2;ctl.close();physical.requestCloseReconcile();
            android.os.Handler.drainPosted();lane.awaitTermination(6,TimeUnit.SECONDS);android.os.Handler.drainPosted();
            INSTANCE.forcedCloseStatus=0;android.os.Handler.deferPosts=false;
        }
    }

    /** Permute both intents, including reversals, around an in-flight constructor and old owner. */
    private static void intentPermutations() throws Throwable {
        Build.VERSION.SDK_INT=34;
        for(AudioRouteAuthority.Mode from:AudioRouteAuthority.Mode.values()){
            for(AudioRouteAuthority.Mode first:AudioRouteAuthority.Mode.values()){
                if(first==from)continue;
                for(AudioRouteAuthority.Mode last:AudioRouteAuthority.Mode.values()){
                    if(last==first)continue;
                    Application app=new Application();app.routeManager=new AudioManager();
                    Hooks hooks=new Hooks();
                    PluginContext runtime=(PluginContext)Proxy.newProxyInstance(PluginContext.class.getClassLoader(),
                            new Class<?>[]{PluginContext.class},(o,m,a)->switch(m.getName()){
                        case "getApplication"->app;case "getHooks"->hooks.api;default->null;
                    });
                    var auth=new AudioRouteAuthority(runtime);auth.install();
                    var physical=new UsbAudioDeviceController(runtime,null);
                    auth.setListener(null,null,physical);
                    Method play=AudioTrack.class.getDeclaredMethod("play"),write=AudioTrack.class.getDeclaredMethod("write",ByteBuffer.class,int.class,int.class),
                            release=AudioTrack.class.getDeclaredMethod("release");
                    if(from!=AudioRouteAuthority.Mode.NATIVE){
                        long f=auth.request(from);
                        check(auth.beginSetup(f)&&auth.commit(f),"initial model grant "+from);
                    }
                    var A=make(auth);
                    call(hooks.interceptor(play,true),play,A,new Object[0],()->{A.play();return null;});
                    // Unlike native output (no steady-state PCM hook), an old
                    // USB-generation unplayed track is provably dormant.
                    AudioTrack dormant=from==AudioRouteAuthority.Mode.NATIVE?null:make(auth);
                    auth.beginCreation(); // in-flight *before* the first intent
                    long previous=auth.request(first);
                    check(!auth.canPrepare(previous),"in-flight constructor prevents first grant");
                    if(dormant!=null){
                        call(hooks.interceptor(play,true),play,dormant,new Object[0],()->{dormant.play();return null;});
                        ByteBuffer preload=ByteBuffer.allocateDirect(16);
                        Object result=call(hooks.interceptor(write,true),write,dormant,new Object[]{preload,16,1},()->{preload.position(16);return 16;});
                        check(dormant.plays==0&&(int)result==AudioTrack.ERROR_DEAD_OBJECT&&preload.position()==0,
                                "old dormant USB ticket cannot first acquire PCM while QUIESCING");
                        call(hooks.interceptor(release,true),release,dormant,new Object[0],()->{dormant.release();return null;});
                    }
                    var B=new AudioTrack();B.playState=1;
                    auth.finishCreation(B,null);
                    var pcm=ByteBuffer.allocateDirect(16);
                    Object accepted=call(hooks.interceptor(write,true),write,B,new Object[]{pcm,16,1},()->{pcm.position(16);return 16;});
                    check((int)accepted==-6 && pcm.position()==0,"cross-generation creation remains revoked");
                    long latest=auth.request(last);
                    check(latest>previous&&!auth.beginSetup(previous),"old intent cannot commit after reversal");
                    // Normal return without release (also if the hook wasn't entered).
                    call(hooks.interceptor(release,true),release,A,new Object[0],()->null);
                    check(A.getState()==1,"short-circuit retained platform track state");
                    if(!(last==AudioRouteAuthority.Mode.NATIVE&&from==AudioRouteAuthority.Mode.NATIVE))
                        check(!auth.canPrepare(latest),"latest intent still blocked by old owner");
                    // Release B then A or A then B in different cases.
                    for(var t:(from.ordinal()%2==0?new AudioTrack[]{B,A}:new AudioTrack[]{A,B}))
                        call(hooks.interceptor(release,true),release,t,new Object[0],()->{t.release();return null;});
                    auth.confirmedRelease(A);auth.confirmedRelease(B);
                    check(auth.beginSetup(latest)&&auth.commit(latest)&&auth.mode()==last&&auth.generation()==latest,
                            "only latest mode committed "+from+"/"+first+"/"+last);
                    if(last!=AudioRouteAuthority.Mode.NATIVE){
                        long n=auth.request(AudioRouteAuthority.Mode.NATIVE);
                        check(auth.beginSetup(n)&&auth.commit(n),"terminal native grant");
                    }
                    auth.close();physical.close();
                    check(hooks.hotWrites()==0,"no abandoned hot hook after safe retirement");
                }
            }
        }
    }
    // Nested constructor/Builder can observe the same exact object across a
    // generation change. Revocation must block new writes, not erase ownership.
    private static void nestedOwnerWithoutReceipt() throws Throwable {
        Build.VERSION.SDK_INT=34;
        for(var from : AudioRouteAuthority.Mode.values()) for(var target : AudioRouteAuthority.Mode.values()) {
            if(from==target) continue;
            Application app=new Application();app.routeManager=new AudioManager();
            Hooks hooks=new Hooks();
            PluginContext runtime=(PluginContext)Proxy.newProxyInstance(PluginContext.class.getClassLoader(),
                    new Class<?>[]{PluginContext.class},(o,m,a)->switch(m.getName()){
                        case "getApplication"->app;case "getHooks"->hooks.api;default->null;
                    });
            var auth=new AudioRouteAuthority(runtime);auth.install();
            var physical=new UsbAudioDeviceController(runtime,null);
            auth.setListener(null,null,physical);
            Method play=AudioTrack.class.getDeclaredMethod("play"),
                    write=AudioTrack.class.getDeclaredMethod("write",ByteBuffer.class,int.class,int.class),
                    release=AudioTrack.class.getDeclaredMethod("release");
            if(from!=AudioRouteAuthority.Mode.NATIVE){
                long first=auth.request(from);
                check(auth.beginSetup(first)&&auth.commit(first),"nested initial mode "+from);
            }
            auth.beginCreation(); // outer Builder
            auth.beginCreation(); // nested constructor
            AudioTrack old=new AudioTrack();
            auth.finishCreation(old,null);
            call(hooks.interceptor(play,true),play,old,new Object[0],()->{old.play();old.pause();return null;});
            long next=auth.request(target);
            auth.finishCreation(old,null); // stale outer completion of the existing ticket
            check(old.getState()==1&&!auth.canPrepare(next),"F03 blocked old ticket still owns resources "+from+"/"+target);
            ByteBuffer bytes=ByteBuffer.allocateDirect(16);
            check((int)call(hooks.interceptor(write,true),write,old,new Object[]{bytes,16,1},
                    ()->{bytes.position(16);return 16;})==AudioTrack.ERROR_DEAD_OBJECT&&bytes.position()==0,
                    "revoked nested ticket cannot submit new PCM");
            call(hooks.interceptor(release,true),release,old,new Object[0],()->null);
            check(!auth.canPrepare(next),"short-circuit release cannot retire old nested owner");
            call(hooks.interceptor(release,true),release,old,new Object[0],()->{old.release();return null;});
            check(auth.beginSetup(next)&&auth.commit(next)&&auth.mode()==target,"exact old release permits latest mode");
            if(target!=AudioRouteAuthority.Mode.NATIVE){
                long n=auth.request(AudioRouteAuthority.Mode.NATIVE);
                check(auth.beginSetup(n)&&auth.commit(n),"return to native");
            }
            auth.close();physical.close();
            check(hooks.hotWrites()==0,"native leaves no hot write hooks after nested retirement");
        }
    }

    private static void releaseDuringOwnedOperation() throws Throwable {
        Build.VERSION.SDK_INT=34;
        Application app=new Application();app.routeManager=new AudioManager();
        Hooks hooks=new Hooks();
        PluginContext runtime=(PluginContext)Proxy.newProxyInstance(PluginContext.class.getClassLoader(),
                new Class<?>[]{PluginContext.class},(o,m,a)->switch(m.getName()){
                    case "getApplication"->app;case "getHooks"->hooks.api;default->null;
                });
        var auth=new AudioRouteAuthority(runtime);auth.install();
        var physical=new UsbAudioDeviceController(runtime,null);
        auth.setListener(null,null,physical);
        long direct=auth.request(AudioRouteAuthority.Mode.EXCLUSIVE);
        check(auth.beginSetup(direct)&&auth.commit(direct),"release-in-flight initial exclusive");
        Method play=AudioTrack.class.getDeclaredMethod("play"),
               release=AudioTrack.class.getDeclaredMethod("release");
        auth.beginCreation();auth.beginCreation();
        var t=new AudioTrack();auth.finishCreation(t,null);
        final long[] token={-1};
        call(hooks.interceptor(play,true),play,t,new Object[0],()->{
            t.play();
            token[0]=auth.request(AudioRouteAuthority.Mode.SYSTEM_MIXER);
            auth.finishCreation(t,null);
            call(hooks.interceptor(release,true),release,t,new Object[0],()->{t.release();return null;});
            check(!auth.canPrepare(token[0])&&physical.busy(),
                    "blocked nested ticket with release receipt still owns raw lease while operation is in flight");
            return null;
        });
        check(!physical.busy()&&auth.beginSetup(token[0])&&auth.commit(token[0]),
                "in-flight return finally retires raw physical ownership and permits transition");
        long nativeToken=auth.request(AudioRouteAuthority.Mode.NATIVE);
        check(auth.beginSetup(nativeToken)&&auth.commit(nativeToken),"settle native after release-in-flight");
        auth.close();physical.close();
    }

    private static void uncertainGateRetirement() throws Throwable {
        Build.VERSION.SDK_INT=34;
        Application app=new Application();app.routeManager=new AudioManager();
        Hooks hooks=new Hooks();
        PluginContext runtime=(PluginContext)Proxy.newProxyInstance(PluginContext.class.getClassLoader(),
                new Class<?>[]{PluginContext.class},(o,m,a)->switch(m.getName()){
                    case "getApplication"->app;case "getHooks"->hooks.api;default->null;
                });
        var auth=new AudioRouteAuthority(runtime);auth.install();
        var physical=new UsbAudioDeviceController(runtime,null);
        auth.setListener(null,null,physical);
        long direct=auth.request(AudioRouteAuthority.Mode.SYSTEM_MIXER);
        check(auth.beginSetup(direct)&&auth.commit(direct),"setup before uncertain removal");
        hooks.failOneHotClose=true;
        long nativeToken=auth.request(AudioRouteAuthority.Mode.NATIVE);
        check(auth.beginSetup(nativeToken)&&auth.commit(nativeToken)&&hooks.hotWrites()==1,
                "native grant with no owned USB resource retains uncertain residual hook");
        var normal=make(auth);
        Method play=AudioTrack.class.getDeclaredMethod("play");
        call(hooks.interceptor(play,true),play,normal,new Object[0],()->{normal.play();return null;});
        var residual=hooks.live.stream().filter(r->r.method.getName().equals("write")
                &&r.priority==PluginHooks.PRIORITY_HIGHEST).findFirst().orElseThrow();
        int ret=(int)call((PluginInterceptor)residual.hook,(Method)residual.method,normal,new Object[0],()->16);
        check(normal.plays==1&&ret==16,"uncertain residual native hook does not suppress ordinary playback");
        boolean refused=false;
        try{auth.request(AudioRouteAuthority.Mode.EXCLUSIVE);}catch(IllegalStateException expected){refused=true;}
        check(refused&&hooks.hotWrites()==1,"uncertain deregistration cannot be replaced by a duplicate gate");
        auth.close();
        check(auth.mode()==AudioRouteAuthority.Mode.NATIVE&&auth.phase()==AudioRouteAuthority.Phase.STABLE,
                "uncertain close preserves native behavior until process/scope teardown");
        hooks.live.clear(); // fixture mimics host scope invalidation, not a plugin release receipt
        physical.close();
    }

    private static void staleFormatOwner() throws Exception {
        Build.VERSION.SDK_INT=33;
        Application app=new Application(); app.routeManager=new AudioManager();
        AudioDeviceInfo initial=new AudioDeviceInfo(11,101);
        app.routeManager.outputs=new AudioDeviceInfo[]{initial};
        PluginContext runtime=(PluginContext)Proxy.newProxyInstance(PluginContext.class.getClassLoader(),
                new Class<?>[]{PluginContext.class},(o,m,a)->m.getName().equals("getApplication")?app:null);
        var dev=new UsbAudioDeviceController(runtime,()->{});
        try {
            check(dev.startListening(),"USB receiver registered");
            UsbDevice prior=app.usb.getDeviceList().values().iterator().next();
            var token=dev.captureAttachment(prior);
            var oldTrack=new AudioTrack();oldTrack.routed=initial;
            var oldState=new UsbExclusiveOutput.SystemTrack(token);
            check(oldState.pin(oldTrack,app.routeManager,dev),"old fallback token binds");
            app.usb.enumerated=false;
            var detach=dev.getClass().getDeclaredMethod("handleRawDetach",UsbDevice.class);detach.setAccessible(true);detach.invoke(dev,prior);
            app.routeManager.outputs=new AudioDeviceInfo[0];dev.reconcilePorts(dev.routeGeneration(),app.routeManager.outputs);
            app.usb.replacement=new UsbDevice();app.usb.enumerated=true;
            var attach=dev.getClass().getDeclaredMethod("handleRawAttach",UsbDevice.class);attach.setAccessible(true);attach.invoke(dev,app.usb.replacement);
            var replacement=new AudioDeviceInfo(11,103);app.routeManager.outputs=new AudioDeviceInfo[]{replacement};
            oldTrack.routed=replacement;
            check(!oldState.pin(oldTrack,app.routeManager,dev)&&!dev.validAttachment(token),
                    "R2 exact same path and id, new epoch cannot authorize old fallback PCM");
            dev.releaseSystemLease(oldState);
            oldTrack.release();
            var newToken=dev.captureAttachment(app.usb.replacement);
            var newTrack=new AudioTrack();newTrack.routed=replacement;
            var newState=new UsbExclusiveOutput.SystemTrack(newToken);
            check(!token.equals(newToken)&&newState.pin(newTrack,app.routeManager,dev),"fresh token/track succeeds");
            dev.releaseSystemLease(newState);
        }finally{dev.close();}
    }

    private static void flushProof() {
        check(!AudioRouteAuthority.flushReceipt(0,0,false,2,2,true),
                "normal void short-circuit with zero head and outstanding PCM proves nothing");
        check(AudioRouteAuthority.flushReceipt(100,0,false,2,2,true),"verified positive-to-zero paused head");
        check(!AudioRouteAuthority.flushReceipt(100,100,false,2,2,true),"short-circuit head unchanged");
        check(!AudioRouteAuthority.flushReceipt(100,0,false,3,3,true),"playing flush cannot certify");
        check(AudioRouteAuthority.flushReceipt(0,0,true,2,2,true),"already proven empty boundary");
    }
    private static void coldStartLateOwnerPreservesPlayIntent() throws Throwable {
        android.os.Handler.deferPosts = true;
        INSTANCE.forcedCloseStatus = 2;
        Build.VERSION.SDK_INT = 34;
        Method play = AudioTrack.class.getDeclaredMethod("play"),
                pause = AudioTrack.class.getDeclaredMethod("pause"),
                stop = AudioTrack.class.getDeclaredMethod("stop"),
                release = AudioTrack.class.getDeclaredMethod("release"),
                write = AudioTrack.class.getDeclaredMethod("write", ByteBuffer.class, int.class, int.class);
        try {
        for (int variant = 0; variant < 4; variant++) {
            // 0 = normal release -> write resumes play
            // 1 = missed release hook (reconcile via retry) -> write resumes play
            // 2 = pause while blocked -> write stays paused (does NOT open DAC)
            // 3 = stop while blocked -> write stays stopped (does NOT open DAC)
            var path = java.nio.file.Files.createTempDirectory("ae-cold-late-play");
            java.nio.file.Files.write(path.resolve("modules-v2"), DIRECT.encode());
            Application app = new Application();
            app.routeManager = new AudioManager() {
                final Set<AudioDeviceCallback> callbacks = Collections.newSetFromMap(new IdentityHashMap<>());
                @Override public void registerAudioDeviceCallback(AudioDeviceCallback cb, android.os.Handler h) {
                    if (!callbacks.add(cb)) throw new AssertionError("duplicated observer");
                }
                @Override public void unregisterAudioDeviceCallback(AudioDeviceCallback cb) {
                    if (!callbacks.remove(cb)) throw new AssertionError("unknown observer");
                }
            };
            app.routeManager.outputs = new AudioDeviceInfo[]{new AudioDeviceInfo(11, 101)};
            Hooks hooks = new Hooks();
            PluginContext runtime = (PluginContext) Proxy.newProxyInstance(PluginContext.class.getClassLoader(),
                    new Class<?>[]{PluginContext.class}, (o, m, a) -> switch (m.getName()) {
                        case "getApplication" -> app;
                        case "getHooks" -> hooks.api;
                        case "getHostPackageName" -> "com.apple.android.music";
                        case "getHostVersionCode" -> 1631L;
                        case "getHostVersionName" -> "7.1";
                        case "getDataDirectory", "getCacheDirectory" -> path.toFile();
                        case "getHostClassLoader" -> UsbRouteAuthorityChecks.class.getClassLoader();
                        default -> null;
                    });
            QualityPlugin plugin = new QualityPlugin();
            try {
                plugin.onLoad(runtime);
                plugin.onStart();
                AudioRouteAuthority auth = (AudioRouteAuthority) field(plugin, "routeAuthority");
                AudioOutputController ctl = (AudioOutputController) field(plugin, "usb");
                UsbExclusiveOutput direct = (UsbExclusiveOutput) field(ctl, "exclusive");
                UsbAudioDeviceController physical = direct.deviceAuthority();
                var lane = (ScheduledThreadPoolExecutor) field(physical, "lane");
                check(auth.mode() == AudioRouteAuthority.Mode.EXCLUSIVE
                        && auth.phase() == AudioRouteAuthority.Phase.STABLE, "cold start ready v=" + variant);

                // 1. Pre-start legacy track appears FIRST (before new track calls play()).
                AudioTrack early = new AudioTrack();
                early.play();
                check(gateWrite(hooks, write, early) == AudioTrack.ERROR_DEAD_OBJECT
                        && auth.awaitingLateRelease(), "late legacy track discovered v=" + variant);
                android.os.Handler.drainPosted();

                // 2. New eligible stereo track is created and calls play() while early is still alive.
                AudioTrack fresh = make(auth);
                var session = direct.createEligibleSession(new AudioAttributes(), new AudioFormat(), 1, false, 8192);
                Method register = UsbExclusiveOutput.class.getDeclaredMethod(
                        "registerSession", AudioTrack.class, UsbExclusiveOutput.VirtualSession.class);
                register.setAccessible(true);
                register.invoke(direct, fresh, session);
                call(hooks.interceptor(play, true), play, fresh, new Object[0],
                        () -> call(hooks.interceptor(play, false), play, fresh, new Object[0], () -> { fresh.play(); return null; }));
                lane.submit(() -> {}).get(3, TimeUnit.SECONDS);
                check(physical.owner() == null && session.playState == 1,
                        "blocked play() never opens DAC while legacy owner lives v=" + variant);

                if (variant == 2) {
                    call(hooks.interceptor(pause, true), pause, fresh, new Object[0],
                            () -> call(hooks.interceptor(pause, false), pause, fresh, new Object[0], () -> { fresh.pause(); return null; }));
                } else if (variant == 3) {
                    call(hooks.interceptor(stop, true), stop, fresh, new Object[0],
                            () -> call(hooks.interceptor(stop, false), stop, fresh, new Object[0], () -> { fresh.stop(); return null; }));
                }

                // 3. Legacy track releases (variant 0/2/3 via release hook; variant 1 via missed hook + retry tick).
                if (variant == 1) {
                    check(android.os.Handler.delayedCount() >= 1, "delayed reconcile armed v=1");
                    early.release();
                    android.os.Handler.tickDelayed();
                } else {
                    call(hooks.interceptor(release, true), release, early, new Object[0], () -> { early.release(); return null; });
                }
                await(() -> !auth.awaitingLateRelease() && auth.notice() == null, "legacy released v=" + variant);

                // 4. Host writes PCM without calling play() a second time!
                ByteBuffer pcm = ByteBuffer.allocateDirect(8192);
                int w1 = (int) call(hooks.interceptor(write, true), write, fresh, new Object[]{pcm, 8192, 1},
                        () -> call(hooks.interceptor(write, false), write, fresh, new Object[]{pcm, 8192, 1}, () -> 8192));
                lane.submit(() -> {}).get(3, TimeUnit.SECONDS);
                android.os.Handler.drainPosted();

                if (variant == 0 || variant == 1) {
                    check(physical.owner() != null && session.playState == 3,
                            "Issue #3: first post-release write restores deferred play and opens DAC v=" + variant);
                    // Wait for stream ready and verify subsequent writes flow instead of returning 0 forever.
                    await(() -> physical.owner() != null && physical.owner().ready, "DAC stream ready v=" + variant);
                    int streamed = Math.max(0, w1);
                    for (int i = 0; i < 10; i++) {
                        ByteBuffer more = ByteBuffer.allocateDirect(4096);
                        int n = (int) call(hooks.interceptor(write, true), write, fresh, new Object[]{more, 4096, 1},
                                () -> call(hooks.interceptor(write, false), write, fresh, new Object[]{more, 4096, 1}, () -> 4096));
                        if (n > 0) streamed += n;
                    }
                    check(streamed > 8192, "Issue #3: PCM streams past initial 8192 prefill without second play() v=" + variant);
                } else {
                    check(physical.owner() == null && session.playState != 3,
                            "Issue #3: pause/stop during wait cancels deferred play v=" + variant);
                }
                call(hooks.interceptor(release, true), release, fresh, new Object[0],
                        () -> call(hooks.interceptor(release, false), release, fresh, new Object[0], () -> { fresh.release(); return null; }));
                lane.submit(() -> {}).get(3, TimeUnit.SECONDS);
                await(() -> INSTANCE.handle == 0 && !physical.outputPending(), "handle closed cleanly v=" + variant);
            } finally {
                plugin.onStop();
                android.os.Handler.drainPosted();
                java.nio.file.Files.deleteIfExists(path.resolve("modules-v2"));
                java.nio.file.Files.deleteIfExists(path);
            }
        }
        } finally {
            android.os.Handler.deferPosts = false;
        }
    }

    public static void main(String[] args) throws Throwable{
        Thread watchdog = new Thread(() -> {
            try { Thread.sleep(20000); } catch (InterruptedException e) { return; }
            Thread.getAllStackTraces().forEach((t, stack) -> { System.err.println(t.getName()); for (var f: stack) System.err.println("  "+f); });
            System.exit(7);
        }, "fixture-timeout");
        watchdog.setDaemon(true);
        watchdog.start();
        hostStartup();
        coldStartLateOwnerPreservesPlayIntent();
        deferredPlayCancelledByConcurrentPauseStopReleaseAndGeneration();
        combined();rawPlatformOwnership();intentPermutations();nestedOwnerWithoutReceipt();releaseDuringOwnedOperation();uncertainGateRetirement();staleFormatOwner();flushProof();
        System.out.println("USB route authority checks: "+checks);
    }

    private static void deferredPlayCancelledByConcurrentPauseStopReleaseAndGeneration() throws Throwable {
        android.os.Handler.deferPosts = true;
        INSTANCE.forcedCloseStatus = 2;
        Build.VERSION.SDK_INT = 34;
        Method play = AudioTrack.class.getDeclaredMethod("play"),
                pause = AudioTrack.class.getDeclaredMethod("pause"),
                stop = AudioTrack.class.getDeclaredMethod("stop"),
                release = AudioTrack.class.getDeclaredMethod("release"),
                write = AudioTrack.class.getDeclaredMethod("write", ByteBuffer.class, int.class, int.class);
        try {
            // Scenarios 0..3: VirtualSession concurrent write inside deferred play vs pause/stop/release/generation.
            // Scenario 4: SystemTrack concurrent write inside deferred play vs pause.
            for (int scenario = 0; scenario < 5; scenario++) {
                var path = java.nio.file.Files.createTempDirectory("ae-deferred-race");
                java.nio.file.Files.write(path.resolve("modules-v2"), DIRECT.encode());
                Application app = new Application();
                app.routeManager = new AudioManager() {
                    final Set<AudioDeviceCallback> callbacks = Collections.newSetFromMap(new IdentityHashMap<>());
                    @Override public void registerAudioDeviceCallback(AudioDeviceCallback cb, android.os.Handler h) {
                        if (!callbacks.add(cb)) throw new AssertionError("duplicated observer");
                    }
                    @Override public void unregisterAudioDeviceCallback(AudioDeviceCallback cb) {
                        if (!callbacks.remove(cb)) throw new AssertionError("unknown observer");
                    }
                };
                app.routeManager.outputs = new AudioDeviceInfo[]{new AudioDeviceInfo(11, 101)};
                Hooks hooks = new Hooks();
                PluginContext runtime = (PluginContext) Proxy.newProxyInstance(PluginContext.class.getClassLoader(),
                        new Class<?>[]{PluginContext.class}, (o, m, a) -> switch (m.getName()) {
                            case "getApplication" -> app;
                            case "getHooks" -> hooks.api;
                            case "getHostPackageName" -> "com.apple.android.music";
                            case "getHostVersionCode" -> 1631L;
                            case "getHostVersionName" -> "7.1";
                            case "getDataDirectory", "getCacheDirectory" -> path.toFile();
                            case "getHostClassLoader" -> UsbRouteAuthorityChecks.class.getClassLoader();
                            default -> null;
                        });
                QualityPlugin plugin = new QualityPlugin();
                try {
                    plugin.onLoad(runtime);
                    plugin.onStart();
                    AudioRouteAuthority auth = (AudioRouteAuthority) field(plugin, "routeAuthority");
                    AudioOutputController ctl = (AudioOutputController) field(plugin, "usb");
                    UsbExclusiveOutput direct = (UsbExclusiveOutput) field(ctl, "exclusive");
                    UsbAudioDeviceController physical = direct.deviceAuthority();
                    var lane = (ScheduledThreadPoolExecutor) field(physical, "lane");

                    AudioTrack early = new AudioTrack();
                    early.play();
                    check(gateWrite(hooks, write, early) == AudioTrack.ERROR_DEAD_OBJECT
                            && auth.awaitingLateRelease(), "race late owner discovered s=" + scenario);
                    android.os.Handler.drainPosted();

                    AudioTrack fresh = make(auth);
                    UsbExclusiveOutput.VirtualSession session = null;
                    UsbExclusiveOutput.SystemTrack sysTrack = null;
                    if (scenario < 4) {
                        session = direct.createEligibleSession(new AudioAttributes(), new AudioFormat(), 1, false, 8192);
                        Method register = UsbExclusiveOutput.class.getDeclaredMethod(
                                "registerSession", AudioTrack.class, UsbExclusiveOutput.VirtualSession.class);
                        register.setAccessible(true);
                        register.invoke(direct, fresh, session);
                    } else {
                        direct.setNativeDolbyRoute(true, true);
                        Method regSys = UsbExclusiveOutput.class.getDeclaredMethod(
                                "registerSystemTrack", AudioTrack.class, boolean.class);
                        regSys.setAccessible(true);
                        regSys.invoke(direct, fresh, true);
                        @SuppressWarnings("unchecked")
                        Map<AudioTrack, UsbExclusiveOutput.SystemTrack> sysMap =
                                (Map<AudioTrack, UsbExclusiveOutput.SystemTrack>) field(direct, "systemTracks");
                        sysTrack = sysMap.get(fresh);
                        check(sysTrack != null, "race system track registered");
                    }

                    call(hooks.interceptor(play, true), play, fresh, new Object[0],
                            () -> call(hooks.interceptor(play, false), play, fresh, new Object[0], () -> { fresh.play(); return null; }));
                    call(hooks.interceptor(release, true), release, early, new Object[0], () -> { early.release(); return null; });
                    await(() -> !auth.awaitingLateRelease(), "race legacy released s=" + scenario);

                    Object monitor = scenario < 4 ? session : sysTrack;
                    var written = new java.util.concurrent.atomic.AtomicInteger(Integer.MIN_VALUE);
                    var workerErr = new java.util.concurrent.atomic.AtomicReference<Throwable>();
                    Thread worker = new Thread(() -> {
                        try {
                            ByteBuffer pcm = ByteBuffer.allocateDirect(8192);
                            int n = (int) call(hooks.interceptor(write, true), write, fresh, new Object[]{pcm, 8192, 1},
                                    () -> call(hooks.interceptor(write, false), write, fresh, new Object[]{pcm, 8192, 1}, () -> 8192));
                            written.set(n);
                        } catch (Throwable t) { workerErr.set(t); }
                    });
                    synchronized (monitor) {
                        worker.start();
                        await(() -> Arrays.stream(worker.getStackTrace())
                                .anyMatch(f -> f.getMethodName().equals("resumeDeferredPlay")
                                        || f.getMethodName().equals("playSession")),
                                "worker blocked at session boundary inside deferred play s=" + scenario);
                        if (scenario == 0 || scenario == 4) {
                            call(hooks.interceptor(pause, true), pause, fresh, new Object[0],
                                    () -> call(hooks.interceptor(pause, false), pause, fresh, new Object[0], () -> { fresh.pause(); return null; }));
                        } else if (scenario == 1) {
                            call(hooks.interceptor(stop, true), stop, fresh, new Object[0],
                                    () -> call(hooks.interceptor(stop, false), stop, fresh, new Object[0], () -> { fresh.stop(); return null; }));
                        } else if (scenario == 2) {
                            call(hooks.interceptor(release, true), release, fresh, new Object[0],
                                    () -> call(hooks.interceptor(release, false), release, fresh, new Object[0], () -> { fresh.release(); return null; }));
                        } else {
                            auth.request(AudioRouteAuthority.Mode.NATIVE);
                        }
                    }
                    worker.join(3000);
                    check(!worker.isAlive() && workerErr.get() == null, "deferred writer unwound cleanly s=" + scenario);
                    lane.submit(() -> {}).get(3, TimeUnit.SECONDS);
                    if (scenario < 4) {
                        int expectedState = scenario == 0 ? 2 : 1;
                        check(session.playState == expectedState && physical.owner() == null,
                                "P1-2: concurrent cancel blocked stale deferred play (state=" + session.playState
                                        + ", owner=" + physical.owner() + ") s=" + scenario);
                    } else {
                        check(!sysTrack.pendingPlay && fresh.plays == 0,
                                "P1-2: concurrent pause cancelled SystemTrack deferred play");
                    }
                    if (fresh.getState() != 0) {
                        call(hooks.interceptor(release, true), release, fresh, new Object[0],
                                () -> call(hooks.interceptor(release, false), release, fresh, new Object[0], () -> { fresh.release(); return null; }));
                    }
                    lane.submit(() -> {}).get(3, TimeUnit.SECONDS);
                } finally {
                    plugin.onStop();
                    android.os.Handler.drainPosted();
                    java.nio.file.Files.deleteIfExists(path.resolve("modules-v2"));
                    java.nio.file.Files.deleteIfExists(path);
                }
            }
        } finally {
            android.os.Handler.deferPosts = false;
        }
    }
}
