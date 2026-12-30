package com.excent.audioenhancer;

import android.app.Application;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import dev.amenhancer.plugin.api.PluginContext;
import java.lang.reflect.Proxy;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import static moe.ouom.neriplayer.core.player.usb.transport.UsbExclusiveNativeBridge.INSTANCE;

public final class UsbAttachmentReceiptChecks {
    private static int checks;
    private static void check(boolean value,String text) {
        if (!value) throw new AssertionError(text);
        ++checks;
    }
    private static Object field(Object o,String name) throws Exception {
        var f=o.getClass().getDeclaredField(name);f.setAccessible(true);return f.get(o);
    }
    private static void invoke(UsbAudioDeviceController c,String method,Class<?>[] params,Object... args) throws Exception {
        var m=c.getClass().getDeclaredMethod(method,params);m.setAccessible(true);m.invoke(c,args);
    }
    private static void await(BooleanSupplier test) throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(6);
        while(!test.getAsBoolean()&&System.nanoTime()<end) Thread.sleep(5);
        check(test.getAsBoolean(),"receipt deadline");
    }
    private static UsbAudioDeviceController controller(Application app){
        PluginContext runtime=(PluginContext)Proxy.newProxyInstance(PluginContext.class.getClassLoader(),
            new Class<?>[]{PluginContext.class},(o,m,a)->m.getName().equals("getApplication")?app:null);
        return new UsbAudioDeviceController(runtime,()->{});
    }
    private static void concurrentClose(boolean receiptRaces) throws Exception {
        Application app=new Application();app.routeManager=new AudioManager();
        var c=controller(app);
        var lane=(ScheduledThreadPoolExecutor)field(c,"lane");
        check(c.startListening(),"concurrent close fixture listener");
        c.acceptStreams(true);
        var stream=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
        check(stream!=null,"concurrent close fixture owner");
        var fd=new UsbDeviceConnection();stream.connection=fd;
        stream.handle=INSTANCE.open(fd,44100,2,16,2);
        INSTANCE.forcedCloseStatus=1;
        c.releaseStream(stream,false);
        lane.submit(()->{}).get(2,TimeUnit.SECONDS);
        var gate=new java.util.concurrent.CountDownLatch(1);
        var failure=new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Runnable close=()->{try{gate.await();c.close();}catch(Throwable e){failure.compareAndSet(null,e);}};
        Thread first=new Thread(close),second=new Thread(close);
        first.start();second.start();
        gate.countDown();
        if(receiptRaces){INSTANCE.forcedCloseStatus=2;c.requestCloseReconcile();}
        first.join(2000);second.join(2000);
        check(!first.isAlive()&&!second.isAlive()&&failure.get()==null,"double close returns safely: "+failure.get());
        check(app.unregisterReceiverCalls==2&&app.receivers.isEmpty(),"exact one listener shutdown");
        if(!receiptRaces) {
            check(!fd.closed&&!lane.isShutdown()&&c.closeInProgress(),"double close keeps late receipt worker and FD");
            INSTANCE.forcedCloseStatus=2;c.requestCloseReconcile();
        }
        await(()->stream.released.get());
        check(fd.closed&&lane.awaitTermination(6,TimeUnit.SECONDS),"receipt closes FD then executor");
        c.close();
        check(app.unregisterReceiverCalls==2,"post-termination close is idempotent");
    }

    private static void parkedOwnership(boolean incompatibleNext, boolean inherit) throws Exception {
        Application app=new Application();app.routeManager=new AudioManager();
        var c=controller(app);
        var lane=(ScheduledThreadPoolExecutor)field(c,"lane");
        check(c.startListening(),"park fixture listener");
        c.acceptStreams(true);
        var stream=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
        check(stream!=null,"park fixture owner");
        var fd=new UsbDeviceConnection();
        long handle=INSTANCE.open(fd,44100,2,16,2);
        // Set up the fake native connection exactly as successful prepare does;
        // run actual release/park/discard/inherit/close methods thereafter.
        synchronized(field(c,"stateLock")) {
            stream.connection=fd;stream.handle=handle;stream.ready=true;
            var f=c.getClass().getDeclaredField("connectedOwner");f.setAccessible(true);f.set(c,stream);
            f=c.getClass().getDeclaredField("connectedDevice");f.setAccessible(true);f.set(c,stream.device);
        }
        c.releaseStream(stream,false);
        lane.submit(()->{}).get(2,TimeUnit.SECONDS);
        check(field(c,"parked")==stream&&c.outputPending()&&!fd.closed,"parked exact owner retained");
        var running=new java.util.concurrent.atomic.AtomicBoolean(true);
        var falseIdle=new java.util.concurrent.atomic.AtomicBoolean(false);
        Thread observer=new Thread(()->{
            while(running.get()) { if(!c.outputPending()) falseIdle.set(true); Thread.onSpinWait(); }
        });
        observer.start();
        UsbAudioDeviceController.ActiveStream next=null;
        try {
            if(inherit) {
                next=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
                check(next!=null,"compatible new reservation");
                var nextOwner=next;
                var m=c.getClass().getDeclaredMethod("inheritInterface",UsbAudioDeviceController.ActiveStream.class);
                m.setAccessible(true);
                check((boolean)lane.submit(()->m.invoke(c,nextOwner)).get(2,TimeUnit.SECONDS),"exact same FD inherited");
                check(next.handle==handle&&next.connection==fd&&stream.released.get()
                        &&field(c,"parked")==null&&field(c,"connectedOwner")==next,"atomic ownership transfer");
                INSTANCE.forcedCloseStatus=1;c.releaseStream(next,false);
            } else if(incompatibleNext) {
                next=c.openStream(48000,2,2,UsbExclusiveConfig.defaults());
                check(next!=null,"incompatible new reservation");
                var nextOwner=next;
                int opens=INSTANCE.opens;
                INSTANCE.forcedCloseStatus=1;
                var m=c.getClass().getDeclaredMethod("prepare",UsbAudioDeviceController.ActiveStream.class);
                m.setAccessible(true);
                check(!(boolean)lane.submit(()->m.invoke(c,nextOwner)).get(2,TimeUnit.SECONDS),
                        "incompatible parked close pending blocks prepare");
                check(INSTANCE.opens==opens&&next.handle==0&&next.connection==null,"no second native owner opened");
                c.releaseStream(next,false);
            } else {
                INSTANCE.forcedCloseStatus=1;c.acceptStreams(false);
            }
            lane.submit(()->{}).get(2,TimeUnit.SECONDS);
            check(!fd.closed&&c.outputPending()&&c.closeInProgress()&&!falseIdle.get(),
                    "park retirement never publishes idle while FD and receipt pending");
        } finally {
            running.set(false);observer.join(2000);
        }
        INSTANCE.forcedCloseStatus=2;c.requestCloseReconcile();
        var closedOwner=inherit?next:stream;
        await(()->closedOwner.released.get());
        check(fd.closed&&!c.outputPending()&&!falseIdle.get(),"confirmed exact close finally permits idle");
        c.close();check(lane.awaitTermination(6,TimeUnit.SECONDS),"park fixture shutdown");
    }

    private static boolean prepareOnLane(UsbAudioDeviceController c, UsbAudioDeviceController.ActiveStream s) throws Exception {
        var lane=(ScheduledThreadPoolExecutor)field(c,"lane");
        var method=c.getClass().getDeclaredMethod("prepare",UsbAudioDeviceController.ActiveStream.class);
        method.setAccessible(true);
        return (boolean)lane.submit(()->method.invoke(c,s)).get(3,TimeUnit.SECONDS);
    }

    private static void alsaVolumeLinkageAndReceiverFlags() throws Exception {
        Build.VERSION.SDK_INT = 34;
        Application app = new Application();
        var manager = new AudioManager();
        app.routeManager = manager;
        var alsaHeadset = new AudioDeviceInfo(AudioDeviceInfo.TYPE_USB_HEADSET, 210, "Moondrop Dawn Pro", "card=1;device=0;");
        manager.outputs = new AudioDeviceInfo[]{alsaHeadset};
        manager.level = 12;
        var c = controller(app);
        var lane = (ScheduledThreadPoolExecutor) field(c, "lane");
        try {
            // Partial failure on second receiver registration must roll back both receivers cleanly.
            app.failSecondReceiverRegistration = true;
            check(!c.startListening() && !c.listenerReady() && app.receivers.isEmpty(),
                    "second receiver registration failure rolls back permission receiver");
            app.failSecondReceiverRegistration = false;
            check(c.startListening() && c.listenerReady() && app.receivers.size() == 2,
                    "both permission and system receivers registered on API 34");
            check(Integer.valueOf(android.content.Context.RECEIVER_NOT_EXPORTED).equals(app.receiverFlags.get(app.receivers.get(0)))
                    && Integer.valueOf(android.content.Context.RECEIVER_EXPORTED).equals(app.receiverFlags.get(app.receivers.get(1))),
                    "permission receiver stays NOT_EXPORTED while system/volume receiver uses RECEIVER_EXPORTED");

            c.acceptStreams(true);
            var stream = c.openStream(44100, 2, 2, UsbExclusiveConfig.defaults());
            check(stream != null && prepareOnLane(c, stream), "ALSA USB headset prepares");
            check(stream.volume != null && stream.volume.following && stream.volume.verified
                    && stream.volume.value == 1 && manager.level == 1 && manager.streamWrites == 1,
                    "single real-Android ALSA USB DAC (card=1;device=0;) links and writes Android system volume");

            // Hardware volume key UP and DOWN broadcasts control DAC volume over real ALSA USB port.
            stream.playing = true;
            stream.allowWrites();
            var pcm = java.nio.ByteBuffer.allocateDirect(16384);
            check(stream.write(pcm, pcm.remaining(), false) > 0, "ALSA test PCM write");
            await(() -> stream.started);
            INSTANCE.confirmTail();
            check(stream.head() > 0 && stream.transferred, "ALSA test PCM transferred");
            manager.level = 2;
            deliverVolumeBroadcast(app, volumeChanged(1, 2));
            await(() -> stream.volume.value == 2);
            manager.level = 1;
            deliverVolumeBroadcast(app, volumeChanged(2, 1));
            await(() -> stream.volume.value == 1);

            // Single DAC exposing both TYPE_USB_DEVICE and TYPE_USB_HEADSET on the same ALSA card=1 stays linked.
            var volume = (UsbVolume.SystemVolume) field(c, "system");
            var alsaDeviceSameCard = new AudioDeviceInfo(AudioDeviceInfo.TYPE_USB_DEVICE, 211, "Moondrop Dawn Pro", "card=1;device=0;");
            // getAudioDevicesForAttributes returns active singleton; getDevices(OUTPUTS) may expose both types on card=1.
            var dualAudio = new AudioManager() {
                @Override public java.util.List<AudioDeviceInfo> getAudioDevicesForAttributes(android.media.AudioAttributes a) {
                    return java.util.List.of(alsaHeadset);
                }
            };
            dualAudio.outputs = new AudioDeviceInfo[]{alsaHeadset, alsaDeviceSameCard};
            dualAudio.level = 5;
            app.routeManager = dualAudio;
            var dualMedia = new UsbMediaVolume(dualAudio, c, () -> stream.attachment);
            var dualRead = dualMedia.read();
            check(dualRead.usable() && dualRead.writable, "same ALSA card exposed as USB_DEVICE + USB_HEADSET remains writable");

            // Two distinct ALSA cards visible in outputs (card=1 and card=2) must NOT guess.
            var secondCard = new AudioDeviceInfo(AudioDeviceInfo.TYPE_USB_DEVICE, 212, "Other DAC", "card=2;device=0;");
            dualAudio.outputs = new AudioDeviceInfo[]{alsaHeadset, secondCard};
            check(!dualMedia.read().usable(), "two ALSA cards visible rejects ambiguous ALSA match");

            // Two physical USB DACs enumerated in UsbManager must NOT guess for ALSA address.
            dualAudio.outputs = new AudioDeviceInfo[]{alsaHeadset};
            app.usb.extra = new UsbDevice(){@Override public int getDeviceId(){return 8;}};
            check(!dualMedia.read().usable(), "two enumerated USB DACs rejects ambiguous ALSA match");
            app.usb.extra = null;

            // Android 9-12 (API 31) fallback links sole ALSA USB DAC when no competing Bluetooth/wired sink exists.
            Build.VERSION.SDK_INT = 31;
            dualAudio.outputs = new AudioDeviceInfo[]{
                    new AudioDeviceInfo(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, 1, "Speaker", ""),
                    alsaHeadset};
            var legacyRead = dualMedia.read();
            check(legacyRead.usable() && legacyRead.writable, "API 31 sole ALSA USB DAC links cleanly");
            dualAudio.outputs = new AudioDeviceInfo[]{
                    new AudioDeviceInfo(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, 2, "AirPods", "AA:BB"),
                    alsaHeadset};
            check(!dualMedia.read().usable(), "API 31 with Bluetooth A2DP present refuses to guess route");
            Build.VERSION.SDK_INT = 34;

            // Toggling systemVolumeLink OFF switches UsbMediaVolume cleanly to independent mode.
            dualMedia.setLinkEnabled(false);
            var indepRead = dualMedia.read();
            check(indepRead.independent && !indepRead.usable() && !indepRead.writable,
                    "disabled systemVolumeLink returns independent reading");
            c.releaseStream(stream, false);
            lane.submit(() -> {}).get(2, TimeUnit.SECONDS);
            c.stopListening();
            check(app.receivers.isEmpty(), "stopListening unregisters both permission and system receivers");
        } finally {
            Build.VERSION.SDK_INT = 33;
            c.close();
            check(lane.awaitTermination(5, TimeUnit.SECONDS), "ALSA linkage fixture closes");
        }
    }

    private static void volumeFingerprint() throws Exception {
        Build.VERSION.SDK_INT=33;
        Application app=new Application(); var manager=new AudioManager(); app.routeManager=manager;
        var original=new AudioDeviceInfo(2,101,"Speaker","speaker-A");
        manager.outputs=new AudioDeviceInfo[]{original};manager.level=15;
        var c=controller(app); check(c.startListening(),"volume fingerprint fixture listener");
        c.acceptStreams(true);
        var stream=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
        check(stream!=null,"volume fixture exact direct reservation");
        var volume=(UsbVolume.SystemVolume)field(c,"system");
        check(!volume.read().usable(),"mere reservation cannot authorize media volume");
        check(prepareOnLane(c,stream),"real controller prepare with fake native report");
        check(INSTANCE.firstGain==0f&&INSTANCE.gainAtPrepare==0f&&INSTANCE.gainAtReport==0f,"new open muted before native format verification");
        check(manager.streamWrites==0,"speaker route never written during init");
        manager.level=3;
        var initial=volume.read();
        check(initial.usable()&&!initial.writable,"actual local route fingerprint readable, not writable");
        boolean refused=false;
        try {volume.write(15,initial,()->true);}catch(IllegalStateException expected){refused=true;}
        check(refused&&manager.level==3&&manager.streamWrites==0,"unrelated speaker write refused even explicit");
        var changed=new AudioDeviceInfo(2,101,"Speaker","speaker-B");
        manager.outputs=new AudioDeviceInfo[]{changed};manager.level=14;
        var later=volume.read();
        check(!later.sameRoute(initial),"same media type/id different address invalidates fingerprint");
        manager.outputs=new AudioDeviceInfo[]{original};manager.level=3;
        var returned=volume.read();
        var epoch=(java.util.concurrent.atomic.AtomicLong)field(c,"mediaVolumeEpoch");
        epoch.incrementAndGet();manager.level=14;
        var reappeared=volume.read();
        check(!reappeared.sameRoute(returned),"A→B→A observed route epoch invalidates same address");
        manager.outputs=new AudioDeviceInfo[]{original,changed};
        check(!volume.read().usable(),"compound route cannot authorize volume write");
        // Exact separate USB with same display name is not the held native attachment.
        app.usb.extra=new UsbDevice(){@Override public int getDeviceId(){return 8;}};
        var otherPort=new AudioDeviceInfo(11,102,"Mock DAC","/dev/bus/usb/001/008");
        manager.outputs=new AudioDeviceInfo[]{otherPort};
        check(!volume.read().usable()&&!volume.read().writable,"other USB DAC route neither readable control authority nor writable");
        app.usb.extra=null;
        var exactPort=new AudioDeviceInfo(11,103);
        manager.outputs=new AudioDeviceInfo[]{exactPort};
        var exact=volume.read();
        check(exact.usable()&&exact.writable,"exact sole USB route writable after verified native prepare");
        volume.write(2,exact,()->true);
        check(manager.level==2&&manager.streamWrites==1,"exact current DAC explicit write");
        app.usb.authorized=false;
        check(!volume.read().usable(),"permission loss invalidates direct volume route");
        try {volume.write(15,exact,()->true);throw new AssertionError("revoked write accepted");}catch(IllegalStateException expected){}
        check(manager.streamWrites==1,"revoked route does not write");
        app.usb.authorized=true;
        c.close();var lane=(ScheduledThreadPoolExecutor)field(c,"lane");check(lane.awaitTermination(5,TimeUnit.SECONDS),"volume fixture closes");
    }

    private static void firstGainAndTrackLease() throws Exception {
        Build.VERSION.SDK_INT=33;
        Application app=new Application();var manager=new AudioManager();app.routeManager=manager;
        manager.outputs=new AudioDeviceInfo[]{new AudioDeviceInfo(11,101)};manager.level=15;
        var c=controller(app);check(c.startListening(),"track lease fixture listener");c.acceptStreams(true);
        var lane=(ScheduledThreadPoolExecutor)field(c,"lane");
        var first=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
        check(first!=null&&prepareOnLane(c,first),"initial native handle verified");
        check(INSTANCE.firstGain==0f&&INSTANCE.gainAtPrepare==0f&&INSTANCE.gainAtReport==0f,"first gain muted through prepare and report");
        check(first.volume.value==1&&!first.volume.muted&&manager.level==1&&manager.streamWrites==1,"writable route verified first nonzero level");
        first.playing=true;
        c.setVolume(first.volume,4);
        await(()->first.volume.value==4);
        int writes=manager.streamWrites;
        long lease=first.volumeLease;
        var oldView=first.volume;
        c.releaseStream(first,false);
        lane.submit(()->{}).get(2,TimeUnit.SECONDS);
        var second=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
        check(second!=null&&prepareOnLane(c,second),"same attachment next track prepare");
        check(second.volumeLease==lease&&second.volumeState==first.volumeState&&second.volume.value==4
                &&second.volume.token!=oldView.token&&manager.streamWrites==writes,"same lease track preserves level, rotates gesture, no reset write");
        second.playing=true;
        // Old queued token cannot affect new stream.
        c.setVolume(oldView,15);
        lane.submit(()->{}).get(2,TimeUnit.SECONDS);
        check(second.volume.value==4&&manager.streamWrites==writes,"retired track gesture has no effect");
        c.releaseStream(second,false);
        lane.submit(()->{}).get(2,TimeUnit.SECONDS);
        c.acceptStreams(false);
        lane.submit(()->{}).get(2,TimeUnit.SECONDS);
        c.acceptStreams(true);manager.level=15;
        var third=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
        check(third!=null&&prepareOnLane(c,third),"new direct lease prepares");
        check(third.volumeLease!=lease&&third.volume.value==1&&manager.level==1,"new direct lease resets first nonzero");
        third.playing=true;c.setVolume(third.volume,0);await(()->third.volume.muted);
        var muteToken=third.volume.token;
        c.releaseStream(third,false);lane.submit(()->{}).get(2,TimeUnit.SECONDS);
        var fourth=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
        check(fourth!=null&&prepareOnLane(c,fourth)&&fourth.volume.muted&&fourth.volume.token!=muteToken,
                "explicit mute persists across same attachment track");
        c.releaseStream(fourth,false);lane.submit(()->{}).get(2,TimeUnit.SECONDS);
        c.acceptStreams(false);lane.submit(()->{}).get(2,TimeUnit.SECONDS);c.acceptStreams(true);
        manager.level=15; // old explicit mute persists on the same physical attachment
        var mutedLease=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
        check(mutedLease!=null&&prepareOnLane(c,mutedLease)&&mutedLease.volume.muted&&manager.level==15,
                "new lease on same attachment respects explicit mute and avoids setting unrelated saved gain");
        mutedLease.playing=true;c.setVolume(mutedLease.volume,4);await(()->mutedLease.volume.value==4);
        app.usb.authorized=false;
        c.snapshot();
        await(()->mutedLease.released.get());
        app.usb.authorized=true;manager.level=15;
        var afterPermission=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
        check(afterPermission!=null&&prepareOnLane(c,afterPermission)&&afterPermission.volume.value==1
                        &&afterPermission.volumeState==mutedLease.volumeState&&afterPermission.volumeLease!=mutedLease.volumeLease,
                "actual revoked permission retires prior volume lease, regrant resets same attachment first level");
        // Independent mute on an unrelated readable route must survive a same-attachment
        // permission regrant even when Android's speaker saved level is nonzero.
        manager.outputs=new AudioDeviceInfo[]{new AudioDeviceInfo(2,201,"Speaker","media-speaker")};
        manager.level=12;
        afterPermission.playing=true;
        deliverVolumeBroadcast(app,new android.content.Intent("android.media.STREAM_DEVICES_CHANGED_ACTION"));
        Thread.sleep(50);lane.submit(()->{}).get(2,TimeUnit.SECONDS);
        c.setVolume(afterPermission.volume,0);await(()->afterPermission.volume.muted);
        check(manager.level==12,"independent local mute never changes unrelated speaker");
        app.usb.authorized=false;c.snapshot();await(()->afterPermission.released.get());
        app.usb.authorized=true;
        var regrantMuted=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
        check(regrantMuted!=null&&prepareOnLane(c,regrantMuted)&&regrantMuted.volume.muted
                        &&regrantMuted.volumeState==afterPermission.volumeState&&manager.level==12,
                "same-attachment regrant keeps explicit independent mute intent");
        c.releaseStream(regrantMuted,false);lane.submit(()->{}).get(2,TimeUnit.SECONDS);
        c.acceptStreams(false);lane.submit(()->{}).get(2,TimeUnit.SECONDS);c.acceptStreams(true);
        // Confirmed physical detach, old port disappearance and same usbfs replug.
        var oldDevice=app.usb.getDeviceList().values().iterator().next();
        app.usb.enumerated=false;manager.outputs=new AudioDeviceInfo[0];
        invoke(c,"handleRawDetach",new Class<?>[]{UsbDevice.class},oldDevice);
        check(c.reconcilePorts(c.routeGeneration(),manager.outputs),"observed actual old AudioPort disappears before replug");
        app.usb.replacement=new UsbDevice();app.usb.enumerated=true;
        invoke(c,"handleRawAttach",new Class<?>[]{UsbDevice.class},app.usb.replacement);
        manager.outputs=new AudioDeviceInfo[]{new AudioDeviceInfo(11,104)};manager.level=15;
        var replug=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
        check(replug!=null&&prepareOnLane(c,replug)&&replug.volume.muted&&replug.volumeState!=afterPermission.volumeState
                        &&manager.level==15&&c.explicitUsbMuteIntent(),
                "new attachment same reused ID/path preserves actual explicit mute but no old gain");
        replug.playing=true;c.setVolume(replug.volume,4);await(()->replug.volume.value==4);
        check(!c.explicitUsbMuteIntent(),"current exact explicit positive gain clears cross-attach mute preference");
        c.releaseStream(replug,false);lane.submit(()->{}).get(2,TimeUnit.SECONDS);
        c.acceptStreams(false);lane.submit(()->{}).get(2,TimeUnit.SECONDS);c.acceptStreams(true);
        manager.level=15;
        var fresh=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
        check(fresh!=null&&prepareOnLane(c,fresh),"fresh lease prepares");
        check(fresh.volume.value==1&&manager.level==1,
                "new lease after explicit unmute starts first nonzero not old gain: actual="
                        +fresh.volume.value+"/"+fresh.volume.max+" media="+manager.level+" following="+fresh.volume.following
                        +" verified="+fresh.volume.verified+" preference="+c.explicitUsbMuteIntent());
        c.releaseStream(fresh,false);lane.submit(()->{}).get(2,TimeUnit.SECONDS);
        c.acceptStreams(false);lane.submit(()->{}).get(2,TimeUnit.SECONDS);c.acceptStreams(true);
        manager.level=15;
        var bad=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
        INSTANCE.invalidReport=true;
        int before=manager.streamWrites;
        try {check(bad!=null&&!prepareOnLane(c,bad),"invalid native format report rejects");}
        finally {INSTANCE.invalidReport=false;}
        check(INSTANCE.gainAtReport==0f&&manager.streamWrites==before&&bad.volume==null&&!bad.volumeVerified,
                "unverified native report leaves gain zero, no write, no verified authority");
        c.releaseStream(bad,false);lane.submit(()->{}).get(2,TimeUnit.SECONDS);
        c.close();check(lane.awaitTermination(5,TimeUnit.SECONDS),"track lease fixture closes");
    }

    private static android.content.Intent volumeChanged(int previous,int next) {
        return new android.content.Intent("android.media.VOLUME_CHANGED_ACTION")
                .putExtra("android.media.EXTRA_VOLUME_STREAM_TYPE",3)
                .putExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE",previous)
                .putExtra("android.media.EXTRA_VOLUME_STREAM_VALUE",next);
    }

    private static void deliverVolumeBroadcast(Application app, android.content.Intent intent) throws Exception {
        var receive=app.usbReceiver.getClass().getDeclaredMethod("onReceive",android.content.Context.class,android.content.Intent.class);
        receive.setAccessible(true);
        receive.invoke(app.usbReceiver,app,intent);
    }

    private static void delayedNumericVolumeBroadcast() throws Exception {
        Build.VERSION.SDK_INT=33;
        Application app=new Application();var manager=new AudioManager();app.routeManager=manager;
        var A=new AudioDeviceInfo(11,101);
        var B=new AudioDeviceInfo(11,102);
        manager.outputs=new AudioDeviceInfo[]{A}; manager.level=3;
        var c=controller(app);
        check(c.startListening(),"delayed broadcast listener");c.acceptStreams(true);
        var stream=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
        check(stream!=null&&prepareOnLane(c,stream),"delayed broadcast actual verified direct owner");
        var lane=(ScheduledThreadPoolExecutor)field(c,"lane");
        try {
            stream.playing=true;
            check(stream.volume.value==1&&manager.level==1,"startup first nonzero");
            manager.level=2;deliverVolumeBroadcast(app,volumeChanged(1,2));
            Thread.sleep(50);lane.submit(()->{}).get(2,TimeUnit.SECONDS);
            check(stream.volume.value==1,"raw step cannot raise while first PCM is not yet transferred");
            // Use actual NeriSession path with deterministic zero PCM, fake native
            // completion and controller start; transferred means a confirmed head.
            stream.allowWrites();
            var zero=java.nio.ByteBuffer.allocateDirect(16384);
            check(stream.write(zero,zero.remaining(),false)>0,"synthetic zero PCM queued through actual writer");
            await(()->stream.started);
            INSTANCE.confirmTail();
            check(stream.head()>0 && stream.transferred,"actual transferred flag from synthetic native receipt");
            c.setVolume(stream.volume,3);
            await(()->stream.volume.value==3);
            var oldEvent=volumeChanged(3,15);
            manager.outputs=new AudioDeviceInfo[]{B};manager.level=3;
            deliverVolumeBroadcast(app,new android.content.Intent("android.media.STREAM_DEVICES_CHANGED_ACTION"));
            Thread.sleep(50);lane.submit(()->{}).get(2,TimeUnit.SECONDS);
            var before=stream.volume;
            manager.level=15;
            deliverVolumeBroadcast(app,oldEvent);
            Thread.sleep(50);lane.submit(()->{}).get(2,TimeUnit.SECONDS);
            check(stream.volume.ratio()<=before.ratio(),"old A 3→15 numeric event cannot amplify B");
            deliverVolumeBroadcast(app,volumeChanged(3,15));
            Thread.sleep(50);lane.submit(()->{}).get(2,TimeUnit.SECONDS);
            check(stream.volume.ratio()<=before.ratio(),"repeat large numeric increase blocked");
            // Re-establish safe known route/baseline with explicit current slider.
            c.setVolume(stream.volume,1);await(()->stream.volume.value==1&&manager.level==1);
            Thread.sleep(120);
            manager.level=2;
            deliverVolumeBroadcast(app,volumeChanged(1,2));
            await(()->stream.volume.value==2);
            check(manager.level==2,"legitimate same-epoch one-step input accepted");
            int writes=manager.streamWrites;
            deliverVolumeBroadcast(app,volumeChanged(1,2)); // repeat cannot grow
            Thread.sleep(150);lane.submit(()->{}).get(2,TimeUnit.SECONDS);
            check(stream.volume.value==2&&manager.streamWrites==writes,"repeated step never accumulates or echoes");
            var speaker=new AudioDeviceInfo(2,301,"Speaker","media-speaker");
            manager.outputs=new AudioDeviceInfo[]{speaker};manager.level=13;
            deliverVolumeBroadcast(app,new android.content.Intent("android.media.STREAM_DEVICES_CHANGED_ACTION"));
            Thread.sleep(50);lane.submit(()->{}).get(2,TimeUnit.SECONDS);
            check(stream.volume.value<=1,"unrelated high saved baseline does not elevate DAC");
            Thread.sleep(120);manager.level=14;
            deliverVolumeBroadcast(app,volumeChanged(13,14));
            await(()->stream.volume.value==2);
            check(manager.level==14&&manager.streamWrites==writes,
                    "high-baseline relative +1 increases only one DAC step, never writes speaker");
            manager.outputs=new AudioDeviceInfo[]{B};manager.level=2;
            deliverVolumeBroadcast(app,new android.content.Intent("android.media.STREAM_DEVICES_CHANGED_ACTION"));
            Thread.sleep(50);lane.submit(()->{}).get(2,TimeUnit.SECONDS);
            c.setVolume(stream.volume,2);await(()->stream.volume.value==2);
            c.acceptStreams(false);Thread.sleep(120);
            manager.level=3;deliverVolumeBroadcast(app,volumeChanged(2,3));
            Thread.sleep(50);lane.submit(()->{}).get(2,TimeUnit.SECONDS);
            check(stream.volume.value==2,"closed admission old owner raw up-step attenuates only");
            c.setVolume(stream.volume,4);await(()->stream.volume.value==4);
            check(manager.level==4,"closed admission old exact owner still accepts explicit slider");
            manager.level=0;
            deliverVolumeBroadcast(app,volumeChanged(2,0));
            await(()->stream.volume.muted);
            check(stream.volume.ratio()==0f,"ordinary mute retained");
        } finally {stream.playing=false;c.close();lane.awaitTermination(5,TimeUnit.SECONDS);}
    }

    private static void hardwareStepPause() throws Exception {
        Build.VERSION.SDK_INT=33;
        Application app=new Application();var manager=new AudioManager();app.routeManager=manager;
        manager.outputs=new AudioDeviceInfo[]{new AudioDeviceInfo(11,101)};manager.level=4;
        var c=controller(app);check(c.startListening(),"hardware step fixture listener");
        c.acceptStreams(true);
        var lane=(ScheduledThreadPoolExecutor)field(c,"lane");
        INSTANCE.hardwareSupported=true;
        try {
            var s=c.openStream(44100,2,2,new UsbExclusiveConfig(true,UsbExclusiveConfig.DEFAULT_BUFFER_MS));
            check(s!=null&&prepareOnLane(c,s)&&s.hardwareVolumeActive,"fake hardware-capable owner initial verified level");
            s.playing=true;s.allowWrites();
            var zero=java.nio.ByteBuffer.allocateDirect(16384);
            check(s.write(zero,zero.remaining(),false)>0,"actual writer before hardware step");
            await(()->s.started);
            INSTANCE.confirmTail();check(s.head()>0&&s.transferred,"synthetic confirmed transfer");
            c.setVolume(s.volume,0);await(()->s.volume.muted);
            check(!s.hardwareVolumeActive&&s.gain.dirty()&&s.started&&c.explicitUsbMuteIntent(),
                    "mute retains dirty control and active native transport, records user intent");
            int pauses=INSTANCE.pauses;
            manager.level=1;
            deliverVolumeBroadcast(app,volumeChanged(0,1));
            await(()->s.volume!=null&&s.volume.value==1&&s.hardwareVolumeActive&&s.started);
            check(INSTANCE.pauses>pauses&&!s.failed&&c.owner()==s&&!c.explicitUsbMuteIntent(),
                    "validated raw zero-to-one step survives intentional native pause and clears mute");
            // Toggling systemVolumeLink mid-hardware-volume write must serialize onto lane without killing the stream.
            var entered = new java.util.concurrent.CountDownLatch(1);
            var resume = new java.util.concurrent.CountDownLatch(1);
            INSTANCE.duringHardwareSet = () -> {
                entered.countDown();
                try { resume.await(3, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            };
            try {
                c.setVolume(s.volume, 2);
                check(entered.await(2, TimeUnit.SECONDS), "entered hardware volume write");
                c.syncLiveSystemVolumeLink(false);
                resume.countDown();
                await(() -> s.volume != null && !s.volume.following && s.volume.max == 100);
                check(!s.failed && c.owner() == s && s.playing,
                        "live systemVolumeLink toggle during hardware volume write keeps USB stream alive");
                // Switching back to linked mode while running must also serialize cleanly without dropping playback.
                c.syncLiveSystemVolumeLink(true);
                await(() -> s.volume != null && s.volume.following && s.volume.max == 15);
                check(!s.failed && c.owner() == s && s.playing,
                        "live systemVolumeLink re-enable keeps USB stream alive");
                // After verified dropped frames drain to queued=0 at a nonzero level, disabling hardware volume may safely restore DAC gain.
                c.setVolume(s.volume, 2);
                await(() -> s.volume != null && s.volume.value == 2 && s.hardwareVolumeActive && s.gain.dirty());
                var extra = java.nio.ByteBuffer.allocateDirect(4096);
                check(s.write(extra, extra.remaining(), false) == 4096, "write before dropped hardware restore");
                INSTANCE.completed += 980;
                INSTANCE.dropped += 44;
                INSTANCE.queued = 0;
                c.syncLiveHardwareVolume(false);
                await(() -> !s.hardwareVolumeActive && !s.gain.dirty());
                check(!s.failed && c.owner() == s && s.playing,
                        "hardware volume restore succeeds when completed+dropped==accepted and queued==0");
                // Re-enabling hardware volume then disabling while queued frames remain MUST still fail closed.
                c.syncLiveHardwareVolume(true);
                await(() -> s.hardwareVolumeActive && s.gain.dirty());
                extra.clear();
                check(s.write(extra, extra.remaining(), false) == 4096 && INSTANCE.queued == 1024,
                        "queued frames present before unsafe hardware restore");
                c.syncLiveHardwareVolume(false);
                await(() -> s.failed);
                check(s.failed && s.gain.dirty(),
                        "hardware volume restore still refuses non-empty queue after prior drops");
            } finally {
                INSTANCE.duringHardwareSet = () -> {};
                resume.countDown();
            }

            // P1 #4A: Transient 1-shot periodic hardware-volume verification failure recovers via single safe retry while muted!
            c.resetAllStreams();
            lane.submit(() -> {}).get(2, TimeUnit.SECONDS);
            c.syncLiveHardwareVolume(true);
            var s2 = c.openStream(44100, 2, 2, new UsbExclusiveConfig(true, UsbExclusiveConfig.DEFAULT_BUFFER_MS));
            check(s2 != null && prepareOnLane(c, s2) && s2.hardwareVolumeActive, "hw verify retry fixture prepared");
            s2.playing = true; s2.allowWrites();
            var buf2 = java.nio.ByteBuffer.allocateDirect(4096);
            check(s2.write(buf2, buf2.remaining(), false) == 4096 && INSTANCE.queued == 1024, "queued frames before transient hw verify glitch");
            await(() -> s2.started);
            int setsBeforeRetry = INSTANCE.hardwareSets, restoresBeforeRetry = INSTANCE.hardwareRestores;
            INSTANCE.hardwareFailRemaining = 1; // transient 300ms timeout on first GET_CUR; second SET_CUR+GET_CUR succeeds!
            s2.gain.hardwareVerified(System.nanoTime() - 2_000_000_000L);
            var levelMethod = UsbAudioDeviceController.class.getDeclaredMethod(
                    "level", s2.getClass(), UsbVolume.View.class, int.class, boolean.class);
            levelMethod.setAccessible(true);
            boolean retryOk = lane.submit(() -> (Boolean) levelMethod.invoke(c, s2, null, 0, false)).get(2, TimeUnit.SECONDS);
            check(retryOk && !s2.failed && s2.hardwareVolumeActive && !INSTANCE.focusMuted
                            && INSTANCE.hardwareSets == setsBeforeRetry + 2 && INSTANCE.hardwareRestores == restoresBeforeRetry,
                    "transient periodic hardware volume glitch recovers via one muted retry and unmutes safely");

            // P1 #4B: Persistent hardware-volume verification failure with queued frames MUST NOT call restoreHardwareVolume,
            // marks attachment hardware-faulted, and allows rebuilt stream to resume safely in software volume mode!
            int restoresBeforeFail = INSTANCE.hardwareRestores;
            INSTANCE.hardwareFailRemaining = 10;
            s2.gain.hardwareVerified(System.nanoTime() - 2_000_000_000L);
            var sampleMethod = UsbAudioDeviceController.class.getDeclaredMethod("sample", s2.getClass());
            sampleMethod.setAccessible(true);
            lane.submit(() -> { sampleMethod.invoke(c, s2); return true; }).get(2, TimeUnit.SECONDS);
            lane.submit(() -> {}).get(2, TimeUnit.SECONDS);
            INSTANCE.hardwareFailRemaining = 0;
            check(s2.failed && s2.gain.dirty() && INSTANCE.hardwareRestores == restoresBeforeFail,
                    "persistent hw verify failure with queued frames never restores DAC volume over queued audio");
            check(c.evaluateTrackRebuild(s2, true, true)
                            == com.excent.audioenhancer.usb.model.UsbTrackRecoveryStateMachine.Decision.REBUILD_HOST_TRACK,
                    "persistent hw verify failure authorizes bounded host track rebuild after close");
            int setsBeforeSwRebuild = INSTANCE.hardwareSets;
            var s3 = c.openStream(44100, 2, 2, new UsbExclusiveConfig(true, UsbExclusiveConfig.DEFAULT_BUFFER_MS));
            check(s3 != null && prepareOnLane(c, s3) && !s3.hardwareVolumeActive && s3.systemGain > 0f
                            && INSTANCE.hardwareSets == setsBeforeSwRebuild && !s3.failed,
                    "rebuilt stream after persistent hardware volume fault runs cleanly in software volume mode");
            // Explicit user re-enable clears the attachment hardware fault.
            s3.playing = true; s3.allowWrites();
            c.syncLiveHardwareVolume(true);
            await(() -> s3.hardwareVolumeActive);
            check(!s3.failed && s3.hardwareVolumeActive, "explicit user re-enable restores hardware volume eligibility");
        } finally {c.close();lane.awaitTermination(5,TimeUnit.SECONDS);INSTANCE.hardwareSupported=false;INSTANCE.hardwareFailRemaining=0;}
    }

    private static void unknownAndCoarseVolume() throws Exception {
        Build.VERSION.SDK_INT=33;
        for(int mode=0;mode<3;mode++) {
            Application app=new Application();var manager=new AudioManager();app.routeManager=manager;
            manager.outputs=mode==0?new AudioDeviceInfo[0]:new AudioDeviceInfo[]{new AudioDeviceInfo(11,101)};
            manager.level=mode==2?1:15;manager.maxVolume=mode==2?1:15;manager.readVolumeError=mode==1;
            var c=controller(app);check(c.startListening(),"unknown/coarse fixture listener");
            c.acceptStreams(true);var lane=(ScheduledThreadPoolExecutor)field(c,"lane");
            try {
                var s=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
                check(s!=null&&prepareOnLane(c,s),"verified physical owner with uncertain or coarse platform scale");
                check(manager.streamWrites==0,"no system write for unknown or coarse scale");
                if(mode==2) {
                    check(s.volume.value==1&&s.volume.max==100&&INSTANCE.level<=.0001f,
                            "confirmed 0/1 route starts independent first of 100 not unity");
                } else {
                    check(s.volume.muted&&INSTANCE.level==0f&&!c.explicitUsbMuteIntent(),
                            "unknown/unreadable route starts zero without inventing explicit mute intent");
                    s.playing=true;
                    if(mode==0) {
                        var before=s.volume;
                        var entered=new java.util.concurrent.CountDownLatch(1);
                        var resume=new java.util.concurrent.CountDownLatch(1);
                        lane.execute(()->{entered.countDown();try{resume.await(2,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}});
                        check(entered.await(2,TimeUnit.SECONDS),"hold lane for stale unknown-route gesture");
                        c.setVolume(before,30);
                        deliverVolumeBroadcast(app,new android.content.Intent("android.media.STREAM_DEVICES_CHANGED_ACTION"));
                        resume.countDown();
                        Thread.sleep(60);lane.submit(()->{}).get(2,TimeUnit.SECONDS);
                        check(s.volume.muted&&s.volume.token!=before.token&&INSTANCE.level==0f,
                                "unknown→unknown observed route transition rejects old positive gesture");
                    }
                    c.setVolume(s.volume,0);
                    await(c::explicitUsbMuteIntent);
                    check(s.volume.muted,"no-op explicit current mute is persistent");
                    c.setVolume(s.volume,10);await(()->s.volume.value==10);
                    check(!c.explicitUsbMuteIntent()&&manager.streamWrites==0,
                            "explicit local unlock clears preference without system write");
                }
            } finally {c.close();lane.awaitTermination(5,TimeUnit.SECONDS);}
        }
    }

    private static void pollVolume(UsbAudioDeviceController c, ScheduledThreadPoolExecutor lane) throws Exception {
        var hint=c.getClass().getDeclaredMethod("volumeHint");hint.setAccessible(true);
        hint.invoke(c);
        // Existing mailbox runs at 12 ms; a later lane marker observes its completion.
        lane.schedule(()->{},40,TimeUnit.MILLISECONDS).get(2,TimeUnit.SECONDS);
    }

    private static void dacVolumeMemory() throws Exception {
        Build.VERSION.SDK_INT = 33;
        var dir = java.nio.file.Files.createTempDirectory("ae-hotplug-volume");
        var store = new com.excent.audioenhancer.usb.UsbDacVolumeStore(dir.toFile());
        var settings = Settings.defaults().withSwitch(Settings.Feature.USB, true)
                .withSwitch(Settings.Feature.USB_EXCLUSIVE, true);
        java.nio.file.Files.write(dir.resolve("modules-v2"), settings.encode());
        Application app = new Application();
        var manager = new AudioManager();
        app.routeManager = manager;
        var a = new UsbDevice(0x1234, 0x5678, "A001", "Mock DAC");
        var b = new UsbDevice(0x1234, 0x5678, "B002", "Mock DAC");
            var denied = new UsbDevice(0x1234, 0x5678, "B002", "Mock DAC") {
                @Override public String getSerialNumber() { throw new SecurityException(); }
            };
            var deniedProduct = new UsbDevice(0x1234, 0x5678, null, "Mock DAC") {
                @Override public String getProductName() { throw new SecurityException(); }
            };
            check(com.excent.audioenhancer.usb.UsbDacVolumeCoordinator.identify(denied) == null
                            && com.excent.audioenhancer.usb.UsbDacVolumeCoordinator.identify(deniedProduct) == null,
                    "denied serial or serial-less product query must not inherit another DAC record");
        app.usb.replacement = a;
        manager.outputs = new AudioDeviceInfo[]{new AudioDeviceInfo(11, 101)};
        var hooks = new UsbRouteAuthorityChecks.Hooks();
        PluginContext runtime = (PluginContext) Proxy.newProxyInstance(PluginContext.class.getClassLoader(),
                new Class<?>[]{PluginContext.class}, (o, method, args) -> switch (method.getName()) {
                    case "getApplication" -> app;
                    case "getHooks" -> hooks.api;
                    case "getHostPackageName" -> "com.apple.android.music";
                    case "getHostVersionCode" -> 1631L;
                    case "getHostVersionName" -> "7.1";
                    case "getDataDirectory", "getCacheDirectory" -> dir.toFile();
                    case "getHostClassLoader" -> UsbAttachmentReceiptChecks.class.getClassLoader();
                    default -> null;
                });
        var plugin = new QualityPlugin();
        android.os.Handler.deferPosts = true;
        try {
            plugin.onLoad(runtime);
            plugin.onStart();
            var output = (AudioOutputController) field(plugin, "usb");
            var c = (UsbAudioDeviceController) field(output, "physical");
            var lane = (ScheduledThreadPoolExecutor) field(c, "lane");
            var defaults = plugin.usbExclusiveConfig();
            check(defaults.systemVolumeLink && defaults.capRememberedDacVolume, "safe link and cap defaults");

            class Hotplug {
                int port = 101;
                void unplug() throws Exception {
                    app.usb.enumerated = false;
                    manager.outputs = new AudioDeviceInfo[0];
                    invoke(c, "handleRawDetach", new Class<?>[]{UsbDevice.class}, app.usb.replacement);
                    check(c.reconcilePorts(c.routeGeneration(), manager.outputs), "old port disappeared");
                    lane.submit(() -> {}).get(3, TimeUnit.SECONDS);
                    await(() -> INSTANCE.handle == 0);
                }
                UsbAudioDeviceController.ActiveStream connect(UsbDevice dac, boolean delayed) throws Exception {
                    if (!app.usb.enumerated) {
                        app.usb.replacement = dac;
                        app.usb.enumerated = true;
                        invoke(c, "handleRawAttach", new Class<?>[]{UsbDevice.class}, dac);
                        manager.outputs = new AudioDeviceInfo[]{new AudioDeviceInfo(11, ++port)};
                    }
                    manager.level = 15;
                    manager.readVolumeError = delayed;
                    // Simulate an open carrying the config snapshot taken before a live toggle.
                    var s = c.openStream(44100, 2, 2, defaults);
                    check(s != null && prepareOnLane(c, s), "verified hotplug " + dac.getSerialNumber());
                    s.playing = true;
                    if (delayed) {
                        check(s.volume.muted && INSTANCE.level == 0f && manager.level == 15, "deferred proof silent");
                        manager.readVolumeError = false;
                        pollVolume(c, lane);
                    }
                    check(s.volume.verified && s.volume.max == 15 && manager.level == s.volume.value,
                            "verified Android volume synchronized on " + dac.getSerialNumber());
                    return s;
                }
                void play(UsbAudioDeviceController.ActiveStream s) throws Exception {
                    s.allowWrites();
                    var pcm = java.nio.ByteBuffer.allocateDirect(16384);
                    check(s.write(pcm, pcm.remaining(), false) > 0, "queued synthetic PCM");
                    await(() -> s.started);
                }
                void saved(String serial, int level) {
                    var saved = store.load().get("sn:1234:5678:" + serial);
                    check(saved != null && saved.value() == level && saved.max() == 15 && saved.muted() == (level == 0),
                            "persisted " + serial + " at " + level + "/15");
                }
            }
            var hot = new Hotplug();
            var first = hot.connect(a, false);
            check(first.volume.value == 1 && store.count() == 0, "unseen A starts at one without saving");
            plugin.setUsbExclusiveVolume(first.volume, 12);
            await(() -> first.volume.value == 12);
            hot.saved("A001", 12);
            var stale = first.volume;
            hot.play(first);
            INSTANCE.holdDrain = true;
            int drains = INSTANCE.drains;
            c.releaseStream(first, true);
            await(() -> INSTANCE.drains > drains);
            plugin.setUsbExclusiveVolume(stale, 3);
            await(() -> first.volume.value == 3);
            hot.saved("A001", 12);
            hot.unplug();
            INSTANCE.holdDrain = false;

            var second = hot.connect(b, false);
            plugin.setUsbExclusiveVolume(stale, 15);
            pollVolume(c, lane);
            check(second.volume.value == 1 && store.count() == 1, "same USB ID, path and PID, distinct serial B");
            hot.play(second);
            INSTANCE.confirmTail();
            check(second.head() > 0 && second.transferred, "B has transferred PCM");
            manager.level = 0;
            deliverVolumeBroadcast(app, volumeChanged(1, 0));
            await(() -> second.volume.muted);
            hot.saved("B002", 0);
            manager.level = 1;
            deliverVolumeBroadcast(app, volumeChanged(0, 1));
            await(() -> second.volume.value == 1);
            hot.saved("B002", 1);
            plugin.setUsbExclusiveVolume(second.volume, 6);
            await(() -> second.volume.value == 6);
            manager.level = 4;
            deliverVolumeBroadcast(app, volumeChanged(5, 4)); // wrong baseline
            await(() -> second.volume.value == 4);
            hot.saved("B002", 6);
            manager.level = 3;
            deliverVolumeBroadcast(app, volumeChanged(4, 3));
            await(() -> second.volume.value == 3);
            hot.saved("B002", 3);
            app.usb.authorized = false;
            c.snapshot();
            lane.submit(() -> {}).get(3, TimeUnit.SECONDS);
            hot.saved("B002", 3);
            hot.unplug();
            app.usb.authorized = true;

            var capped = hot.connect(a, true);
            check(capped.volume.value == 9, "deferred route restores 60% with a writable system proof");
            hot.saved("A001", 12);
            // Turning off systemVolumeLink switches live to independent 0..100% slider, ignores system broadcasts,
            // while always-on DAC volume memory keeps saving and restoring on replug.
            plugin.updateUsbExclusiveConfig(defaults.withSystemVolumeLink(false));
            await(() -> capped.volume != null && !capped.volume.following && capped.volume.max == 100);
            int writesBeforeUnlinked = manager.streamWrites;
            plugin.setUsbExclusiveVolume(capped.volume, 40);
            await(() -> capped.volume.value == 40);
            check(manager.streamWrites == writesBeforeUnlinked, "unlinked slider never writes Android AudioManager");
            manager.level = 0;
            deliverVolumeBroadcast(app, volumeChanged(9, 0));
            lane.submit(() -> {}).get(3, TimeUnit.SECONDS);
            check(capped.volume.value == 40 && !capped.volume.muted, "unlinked mode ignores system volume broadcasts");
            // Unrelated STREAM_DEVICES_CHANGED_ACTION while unlinked must never drop volume to 1% or block gestures/mute.
            plugin.setUsbExclusiveVolume(capped.volume, 41);
            await(() -> capped.volume.value == 41);
            deliverVolumeBroadcast(app, new android.content.Intent("android.media.STREAM_DEVICES_CHANGED_ACTION"));
            lane.submit(() -> {}).get(3, TimeUnit.SECONDS);
            check(capped.volume.value == 41 && !capped.volume.muted, "unlinked route broadcast preserves 41%");
            plugin.setUsbExclusiveVolume(capped.volume, 39);
            await(() -> capped.volume.value == 39);
            deliverVolumeBroadcast(app, new android.content.Intent("android.media.STREAM_DEVICES_CHANGED_ACTION"));
            plugin.setUsbExclusiveVolume(capped.volume, 0);
            await(() -> capped.volume.value == 0 && capped.volume.muted && capped.systemGain == 0f);
            plugin.setUsbExclusiveVolume(capped.volume, 40);
            await(() -> capped.volume.value == 40 && !capped.volume.muted);
            deliverVolumeBroadcast(app, new android.content.Intent("android.media.STREAM_DEVICES_CHANGED_ACTION"));
            pollVolume(c, lane);
            check(capped.volume.value == 40 && !capped.volume.muted && manager.streamWrites == writesBeforeUnlinked,
                    "unlinked route broadcast + poll preserves 40% without system writes");
            hot.unplug();
            // Replugging while still unlinked restores remembered 40/100 directly (under 60% cap) without system writes.
            app.usb.replacement = a;
            app.usb.enumerated = true;
            invoke(c, "handleRawAttach", new Class<?>[]{UsbDevice.class}, a);
            manager.outputs = new AudioDeviceInfo[]{new AudioDeviceInfo(22, 199, "USB DAC A", "card=1;device=0;")};
            manager.level = 15;
            var unlinkedReplug = c.openStream(44100, 2, 2, plugin.usbExclusiveConfig());
            check(unlinkedReplug != null && prepareOnLane(c, unlinkedReplug), "unlinked replug prepares");
            check(unlinkedReplug.volume.value == 40 && unlinkedReplug.volume.max == 100 && !unlinkedReplug.volume.following
                    && manager.streamWrites == writesBeforeUnlinked,
                    "unlinked replug restores remembered volume independently");
            hot.unplug();
            plugin.updateUsbExclusiveConfig(defaults.withCapRememberedDacVolume(false));
            // Restore A001 back to 12/15 before testing uncapped restore.
            var relinked = hot.connect(a, false);
            plugin.setUsbExclusiveVolume(relinked.volume, 12);
            await(() -> relinked.volume.value == 12);
            hot.saved("A001", 12);
            hot.unplug();
            var restored = hot.connect(a, false);
            check(restored.volume.value == 12 && plugin.rememberedDacVolumeCount() == 2,
                    "uncapped restore reads original A level");
            hot.saved("A001", 12);
            var gate = new java.util.concurrent.CountDownLatch(1);
            lane.execute(() -> {
                try { gate.await(3, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            try {
                plugin.setUsbExclusiveVolume(restored.volume, 8);
                plugin.clearRememberedDacVolumes();
                check(plugin.rememberedDacVolumeCount() == 0 && !java.nio.file.Files.exists(dir.resolve(
                        com.excent.audioenhancer.usb.UsbDacVolumeStore.FILENAME)), "clear removes cache and disk");
            } finally { gate.countDown(); }
            await(() -> restored.volume.value == 8);
            check(store.count() == 0 && plugin.rememberedDacVolumeCount() == 0, "queued pre-clear drag cannot repopulate");
            hot.unplug();
            var cleared = hot.connect(a, false);
            check(cleared.volume.value == 1 && store.count() == 0, "cleared A starts as unseen");
            var unchanged = cleared.volume;
            plugin.setUsbExclusiveVolume(unchanged, 1);
            await(() -> cleared.volume != unchanged);
            hot.saved("A001", 1);
            plugin.clearRememberedDacVolumes();
            hot.play(cleared);
            INSTANCE.holdDrain = true;
            int before = INSTANCE.drains;
            c.releaseStream(cleared, true);
            await(() -> INSTANCE.drains > before);
            plugin.setUsbExclusiveVolume(cleared.volume, 0);
            await(() -> plugin.rememberedDacVolumeCount() == 1);
            hot.saved("A001", 0);
            hot.unplug();
        } finally {
            INSTANCE.holdDrain = false;
            plugin.onStop();
            android.os.Handler.drainPosted();
            android.os.Handler.deferPosts = false;
            store.clear();
            java.nio.file.Files.deleteIfExists(dir.resolve(UsbExclusiveConfig.FILENAME));
            java.nio.file.Files.deleteIfExists(dir.resolve("modules-v2"));
            java.nio.file.Files.deleteIfExists(dir);
        }
    }

    private static void deferredFirstProof() throws Exception {
        Build.VERSION.SDK_INT=33;
        // 0 unknown→exact; 1 read failure→exact; 2 unknown→relative speaker;
        // 3 actual mute seen while unknown; 4 explicit zero while unknown;
        // 5 explicit positive while unknown.
        for(int mode=0;mode<6;mode++) {
            Application app=new Application();var manager=new AudioManager();app.routeManager=manager;
            var usb=new AudioDeviceInfo(11,101);
            var speaker=new AudioDeviceInfo(2,201,"Speaker","media-speaker");
            manager.outputs=mode==1?new AudioDeviceInfo[]{usb}:new AudioDeviceInfo[0];
            manager.readVolumeError=mode==1;manager.level=mode==3?0:13;
            var c=controller(app);check(c.startListening(),"deferred first-proof fixture listener");
            c.acceptStreams(true);var lane=(ScheduledThreadPoolExecutor)field(c,"lane");
            try {
                var s=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
                check(s!=null&&prepareOnLane(c,s)&&s.volume.muted&&INSTANCE.level==0f
                        &&manager.streamWrites==0&&!c.explicitUsbMuteIntent(),
                        "initial unknown/read failure or actual mute zero without persisted user inference");
                s.playing=true;
                if(mode==4) {
                    c.setVolume(s.volume,0);
                    await(c::explicitUsbMuteIntent);
                } else if(mode==5) {
                    c.setVolume(s.volume,10);await(()->s.volume.value==10);
                    check(manager.streamWrites==0,"explicit unknown-route slider remains independent");
                }
                manager.readVolumeError=false;manager.outputs=new AudioDeviceInfo[]{mode==2?speaker:usb};manager.level=13;
                if(mode!=1) deliverVolumeBroadcast(app,new android.content.Intent("android.media.STREAM_DEVICES_CHANGED_ACTION"));
                pollVolume(c,lane);
                if(mode<3) {
                    check(s.volume.value==1&&s.volume.max==15&&!s.volume.muted
                                    &&INSTANCE.level>0f&&INSTANCE.level<=1f/225+1e-6f,
                            "first trustworthy unmuted route spends only one first step");
                    check(manager.level==(mode==2?13:1)&&manager.streamWrites==(mode==2?0:1),
                            "exact first proof syncs system index1; relative first proof never writes speaker");
                    int writes=manager.streamWrites;
                    // Higher subsequent system value seen by ordinary poll is not a new startup budget.
                    manager.level=15;pollVolume(c,lane);pollVolume(c,lane);
                    check(s.volume.value==1&&manager.level==15&&manager.streamWrites==writes,
                            "repeated/high baseline polls never raise or echo");
                    manager.outputs=new AudioDeviceInfo[0];
                    deliverVolumeBroadcast(app,new android.content.Intent("android.media.STREAM_DEVICES_CHANGED_ACTION"));
                    pollVolume(c,lane);
                    check(s.volume.muted&&INSTANCE.level==0f,"subsequent route loss safely mutes");
                    manager.outputs=new AudioDeviceInfo[]{mode==2?speaker:usb};manager.level=13;
                    deliverVolumeBroadcast(app,new android.content.Intent("android.media.STREAM_DEVICES_CHANGED_ACTION"));
                    pollVolume(c,lane);pollVolume(c,lane);
                    check(s.volume.muted&&INSTANCE.level==0f&&manager.level==13&&manager.streamWrites==writes,
                            "same-lease recovery cannot spend second first-step budget");
                } else if(mode<5) {
                    check(s.volume.muted&&INSTANCE.level==0f&&manager.level==13&&manager.streamWrites==0,
                            "actual mute or current explicit zero ends pending proof and prevents auto-unlock");
                } else {
                    check(s.volume.ratio()<=.10f&&manager.level==13&&manager.streamWrites==0,
                            "explicit positive interaction ends pending proof, later route never auto-syncs high value");
                }
            } finally {c.close();lane.awaitTermination(5,TimeUnit.SECONDS);}
        }
    }

    private static void pendingFirstProofExplicitMuteRace() throws Exception {
        Build.VERSION.SDK_INT=33;
        Application app=new Application();var manager=new AudioManager();app.routeManager=manager;
        manager.outputs=new AudioDeviceInfo[0];manager.level=13;
        var c=controller(app);check(c.startListening(),"pending explicit mute race listener");
        c.acceptStreams(true);var lane=(ScheduledThreadPoolExecutor)field(c,"lane");
        var resume=new java.util.concurrent.CountDownLatch(1);
        try {
            var s=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
            check(s!=null&&prepareOnLane(c,s)&&s.volume.muted&&INSTANCE.level==0f,
                    "initial unknown route provisional zero");
            s.playing=true;
            var entered=new java.util.concurrent.CountDownLatch(1);
            lane.execute(()->{entered.countDown();try{resume.await(3,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}});
            check(entered.await(2,TimeUnit.SECONDS),"hold actual control lane for queued explicit zero");
            long epoch=c.mediaVolumeEpoch();
            c.setVolume(s.volume,0); // still-current unknown-route explicit mute
            manager.outputs=new AudioDeviceInfo[]{new AudioDeviceInfo(11,101)};manager.level=13;
            // No observed route-change event; the queued user token is still current
            // when the actual lane first sees a trustworthy unmuted route.
            check(c.mediaVolumeEpoch()==epoch,"no observed epoch change");
            resume.countDown();
            lane.submit(()->{}).get(2,TimeUnit.SECONDS);
            await(c::explicitUsbMuteIntent);
            check(s.volume.muted&&INSTANCE.level==0f&&manager.level==13&&manager.streamWrites==0,
                    "current explicit zero wins over first proof and commits real preference without write");
            pollVolume(c,lane);pollVolume(c,lane);
            check(s.volume.muted&&INSTANCE.level==0f&&manager.level==13&&manager.streamWrites==0,
                    "later proof poll cannot auto-unlock explicit zero");
        } finally {resume.countDown();c.close();lane.awaitTermination(5,TimeUnit.SECONDS);}
    }

    private static void trackChangeDescriptorGlitchDoesNotRaiseVolume() throws Exception {
        Build.VERSION.SDK_INT = 33;
        var dir = java.nio.file.Files.createTempDirectory("ae-track-glitch-vol");
        try {
            // Pre-populate 12/15 for both serial-based and serial-less DAC identities.
            var store = new com.excent.audioenhancer.usb.UsbDacVolumeStore(dir.toFile());
            var mem = new com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine();
            var serialId = com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.DacIdentity.of(
                    0x1234, 0x5678, "S-GLITCH", "Fixture", "Glitch DAC");
            var modelId = com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.DacIdentity.of(
                    0x1234, 0x5678, null, "Fixture", "Glitch DAC");
            check(com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.DacIdentity.of(
                    0x1234, 0x5678, null, "Fixture", null) == null,
                    "U1: missing product without serial produces null persistence identity");
            mem.recordUserCommittedVolume(serialId,
                    com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.CommitSource.EXPLICIT_SLIDER,
                    true, true, 12, 15, false, 100L);
            mem.recordUserCommittedVolume(modelId,
                    com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.CommitSource.EXPLICIT_SLIDER,
                    true, true, 12, 15, false, 200L);
            store.save(mem.snapshot());

            // Case A: product name transiently returns null on song 2 while user is at 2/15.
            boolean[] hideProduct = {false};
            var flakyProductDac = new UsbDevice(0x1234, 0x5678, null, "Glitch DAC") {
                @Override public String getProductName() { return hideProduct[0] ? null : super.getProductName(); }
            };
            Application appA = new Application();
            var mgrA = new AudioManager();
            mgrA.outputs = new AudioDeviceInfo[]{new AudioDeviceInfo(11, 101)};
            mgrA.level = 15;
            appA.routeManager = mgrA;
            appA.usb.replacement = flakyProductDac;
            PluginContext rtA = (PluginContext) Proxy.newProxyInstance(PluginContext.class.getClassLoader(),
                    new Class<?>[]{PluginContext.class}, (o, m, args) -> switch (m.getName()) {
                        case "getApplication" -> appA;
                        case "getDataDirectory", "getCacheDirectory" -> dir.toFile();
                        default -> null;
                    });
            var cA = new UsbAudioDeviceController(rtA, () -> {});
            var laneA = (ScheduledThreadPoolExecutor) field(cA, "lane");
            try {
                check(cA.startListening(), "case A listener");
                cA.acceptStreams(true);
                var cfg = UsbExclusiveConfig.defaults();
                var s1 = cA.openStream(44100, 2, 2, cfg);
                check(s1 != null && prepareOnLane(cA, s1) && s1.volume.value == 9, "case A initial 60%-capped 9/15");
                s1.playing = true;
                cA.setVolume(s1.volume, 2);
                await(() -> s1.volume.value == 2);
                cA.releaseStream(s1, false);
                laneA.submit(() -> {}).get(2, TimeUnit.SECONDS);
                hideProduct[0] = true;
                var s2 = cA.openStream(48000, 2, 2, cfg);
                check(s2 != null && s2.volumeState == s1.volumeState && prepareOnLane(cA, s2)
                                && s2.volume.value == 2,
                        "Issue #5A: transient missing product name on song 2 keeps 2/15 instead of jumping to 9/15");
                cA.releaseStream(s2, false);
            } finally { cA.close(); laneA.awaitTermination(5, TimeUnit.SECONDS); }

            // Case B: serial number fails with SecurityException on song 1 (starts 1/15), succeeds on song 2.
            boolean[] denySerial = {true};
            var flakySerialDac = new UsbDevice(0x1234, 0x5678, "S-GLITCH", "Glitch DAC") {
                @Override public String getSerialNumber() {
                    if (denySerial[0]) throw new SecurityException("transient serial denial");
                    return super.getSerialNumber();
                }
            };
            Application appB = new Application();
            var mgrB = new AudioManager();
            mgrB.outputs = new AudioDeviceInfo[]{new AudioDeviceInfo(11, 101)};
            mgrB.level = 15;
            appB.routeManager = mgrB;
            appB.usb.replacement = flakySerialDac;
            PluginContext rtB = (PluginContext) Proxy.newProxyInstance(PluginContext.class.getClassLoader(),
                    new Class<?>[]{PluginContext.class}, (o, m, args) -> switch (m.getName()) {
                        case "getApplication" -> appB;
                        case "getDataDirectory", "getCacheDirectory" -> dir.toFile();
                        default -> null;
                    });
            var cB = new UsbAudioDeviceController(rtB, () -> {});
            var laneB = (ScheduledThreadPoolExecutor) field(cB, "lane");
            try {
                check(cB.startListening(), "case B listener");
                cB.acceptStreams(true);
                var cfg = UsbExclusiveConfig.defaults();
                var s1 = cB.openStream(44100, 2, 2, cfg);
                check(s1 != null && prepareOnLane(cB, s1) && s1.volume.value == 1,
                        "case B denied serial starts safely at 1/15");
                cB.releaseStream(s1, false);
                laneB.submit(() -> {}).get(2, TimeUnit.SECONDS);
                denySerial[0] = false;
                var s2 = cB.openStream(48000, 2, 2, cfg);
                check(s2 != null && s2.volumeState == s1.volumeState && prepareOnLane(cB, s2)
                                && s2.volume.value == 1,
                        "Issue #5B: serial recovering from unreadable to readable on same connection stays at 1/15");
                // Issue #1 (round 2): manual adjustment after serial recovers MUST save 2/15 under S-GLITCH!
                s2.playing = true;
                cB.setVolume(s2.volume, 2);
                await(() -> s2.volume.value == 2);
                var savedAfterRecover = store.load().get(serialId.storageKey());
                check(savedAfterRecover != null && savedAfterRecover.value() == 2 && savedAfterRecover.max() == 15,
                        "Issue #1R2: recovered serial persists manual 2/15 instead of leaving stale 12/15");
                cB.releaseStream(s2, false);
                laneB.submit(() -> {}).get(2, TimeUnit.SECONDS);
                // Deterministic close-receipt-pending Busy + retry contrast on detach -> replug!
                INSTANCE.forcedCloseStatus = 1;
                appB.usb.enumerated = false;
                invoke(cB, "handleRawDetach", new Class<?>[]{UsbDevice.class}, flakySerialDac);
                mgrB.outputs = new AudioDeviceInfo[0];
                cB.reconcilePorts(cB.routeGeneration(), mgrB.outputs);
                laneB.submit(() -> {}).get(2, TimeUnit.SECONDS);
                appB.usb.enumerated = true;
                invoke(cB, "handleRawAttach", new Class<?>[]{UsbDevice.class}, flakySerialDac);
                mgrB.outputs = new AudioDeviceInfo[]{new AudioDeviceInfo(11, 102)};
                mgrB.level = 15;
                boolean busyWhileClosing = false;
                try { cB.openStream(44100, 2, 2, cfg); }
                catch (UsbAudioDeviceController.Busy expected) { busyWhileClosing = true; }
                check(busyWhileClosing && cB.closeInProgress(),
                        "pending native close receipt on detach legitimately rejects premature open with Busy");
                INSTANCE.forcedCloseStatus = 2;
                cB.requestCloseReconcile();
                await(() -> !cB.closeInProgress());
                var s3 = cB.openStream(44100, 2, 2, cfg);
                check(s3 != null && prepareOnLane(cB, s3) && s3.volume.value == 2,
                        "Issue #1R2: replug after recovered-serial adjustment restores 2/15 instead of 9/15");
                cB.releaseStream(s3, false);
                laneB.submit(() -> {}).get(2, TimeUnit.SECONDS);
            } finally { INSTANCE.forcedCloseStatus = 2; cB.close(); laneB.awaitTermination(5, TimeUnit.SECONDS); }

            // Case U1: two distinct physical attachments sharing VID/PID with null serial & missing descriptors
            // must NEVER share remembered high volume (12/15 -> B stays safely at 1/15 with cap ON and OFF).
            var anonA = new UsbDevice(0x2345, 0x6789, null, "Anon A") {
                @Override public int getDeviceId() { return 41; }
                @Override public String getProductName() { return null; }
                @Override public String getManufacturerName() { return null; }
            };
            var anonB = new UsbDevice(0x2345, 0x6789, null, "Anon B") {
                @Override public int getDeviceId() { return 42; }
                @Override public String getProductName() { return null; }
                @Override public String getManufacturerName() { return null; }
            };
            check(com.excent.audioenhancer.usb.UsbDacVolumeCoordinator.identify(anonA) == null
                            && com.excent.audioenhancer.usb.UsbDacVolumeCoordinator.identify(anonB) == null,
                    "U1: missing serial and descriptors produce null persistence identity");
            Application appU1 = new Application();
            var mgrU1 = new AudioManager();
            mgrU1.outputs = new AudioDeviceInfo[]{new AudioDeviceInfo(11, 201, "Anon A", "/dev/bus/usb/001/041")};
            mgrU1.level = 15;
            appU1.routeManager = mgrU1;
            appU1.usb.replacement = anonA;
            PluginContext rtU1 = (PluginContext) Proxy.newProxyInstance(PluginContext.class.getClassLoader(),
                    new Class<?>[]{PluginContext.class}, (o, m, args) -> switch (m.getName()) {
                        case "getApplication" -> appU1;
                        case "getDataDirectory", "getCacheDirectory" -> dir.toFile();
                        default -> null;
                    });
            var cU1 = new UsbAudioDeviceController(rtU1, () -> {});
            var laneU1 = (ScheduledThreadPoolExecutor) field(cU1, "lane");
            try {
                check(cU1.startListening(), "U1 listener");
                cU1.acceptStreams(true);
                var uncappedCfg = UsbExclusiveConfig.defaults().withCapRememberedDacVolume(false);
                var sa = cU1.openStream(44100, 2, 2, uncappedCfg);
                check(sa != null && prepareOnLane(cU1, sa) && sa.volume.value == 1,
                        "U1: anonymous DAC A starts safely at 1/15");
                sa.playing = true;
                cU1.setVolume(sa.volume, 12);
                await(() -> sa.volume.value == 12);
                cU1.releaseStream(sa, false);
                laneU1.submit(() -> {}).get(2, TimeUnit.SECONDS);
                appU1.usb.enumerated = false;
                invoke(cU1, "handleRawDetach", new Class<?>[]{UsbDevice.class}, anonA);
                mgrU1.outputs = new AudioDeviceInfo[0];
                cU1.reconcilePorts(cU1.routeGeneration(), mgrU1.outputs);
                laneU1.submit(() -> {}).get(2, TimeUnit.SECONDS);
                appU1.usb.replacement = anonB;
                appU1.usb.enumerated = true;
                invoke(cU1, "handleRawAttach", new Class<?>[]{UsbDevice.class}, anonB);
                mgrU1.outputs = new AudioDeviceInfo[]{new AudioDeviceInfo(11, 202, "Anon B", "/dev/bus/usb/001/042")};
                mgrU1.level = 15;
                var sb = cU1.openStream(44100, 2, 2, uncappedCfg);
                check(sb != null && prepareOnLane(cU1, sb) && sb.volume.value == 1,
                        "U1: distinct anonymous DAC B starts safely at 1/15 (never inherits A's 12/15)");
                cU1.releaseStream(sb, false);
                laneU1.submit(() -> {}).get(2, TimeUnit.SECONDS);
            } finally { cU1.close(); laneU1.awaitTermination(5, TimeUnit.SECONDS); }

            // Case C (Review P1-1): serial returns null (fallback modelId=12/15 -> capped 9/15), then serial recovers,
            // user saves 2/15 (and later 0/15 mute), then lease changes on the SAME physical connection
            // (acceptStreams false/true, permission revoke+regrant, nativeDolby toggle) -> MUST read refined serial!
            boolean[] nullSerial = {true};
            var nullSerialDac = new UsbDevice(0x1234, 0x5678, "S-GLITCH", "Glitch DAC") {
                @Override public String getSerialNumber() { return nullSerial[0] ? null : super.getSerialNumber(); }
            };
            store.save(mem.snapshot()); // Restore 12/15 for both modelId and serialId
            Application appC = new Application();
            var mgrC = new AudioManager();
            mgrC.outputs = new AudioDeviceInfo[]{new AudioDeviceInfo(11, 101)};
            mgrC.level = 15;
            appC.routeManager = mgrC;
            appC.usb.replacement = nullSerialDac;
            PluginContext rtC = (PluginContext) Proxy.newProxyInstance(PluginContext.class.getClassLoader(),
                    new Class<?>[]{PluginContext.class}, (o, m, args) -> switch (m.getName()) {
                        case "getApplication" -> appC;
                        case "getDataDirectory", "getCacheDirectory" -> dir.toFile();
                        default -> null;
                    });
            var cC = new UsbAudioDeviceController(rtC, () -> {});
            var laneC = (ScheduledThreadPoolExecutor) field(cC, "lane");
            try {
                check(cC.startListening(), "case C listener");
                cC.acceptStreams(true);
                var cfg = UsbExclusiveConfig.defaults();
                var s1 = cC.openStream(44100, 2, 2, cfg);
                check(s1 != null && prepareOnLane(cC, s1) && s1.volume.value == 9,
                        "P1-1: initial null serial restores capped model 9/15");
                cC.releaseStream(s1, false);
                laneC.submit(() -> {}).get(2, TimeUnit.SECONDS);
                nullSerial[0] = false;
                var s2 = cC.openStream(48000, 2, 2, cfg);
                check(s2 != null && s2.volumeState == s1.volumeState && prepareOnLane(cC, s2)
                                && s2.volume.value == 9,
                        "P1-1: same-lease identity refinement never raises live playback volume");
                s2.playing = true;
                cC.setVolume(s2.volume, 2);
                await(() -> s2.volume.value == 2);
                var savedSerial = store.load().get(serialId.storageKey());
                check(savedSerial != null && savedSerial.value() == 2, "P1-1: manual 2/15 saved under serial");
                cC.releaseStream(s2, false);
                laneC.submit(() -> {}).get(2, TimeUnit.SECONDS);

                // New lease via acceptStreams(false/true) on SAME physical device -> MUST restore 2/15, NOT 9/15!
                cC.acceptStreams(false);
                laneC.submit(() -> {}).get(2, TimeUnit.SECONDS);
                cC.acceptStreams(true);
                mgrC.level = 15;
                var s3 = cC.openStream(44100, 2, 2, cfg);
                check(s3 != null && s3.volumeState == s1.volumeState && prepareOnLane(cC, s3)
                                && s3.volume.value == 2 && mgrC.level == 2,
                        "P1-1: new lease on same attachment reads refined serial 2/15 instead of stale model 9/15");
                cC.releaseStream(s3, false);
                laneC.submit(() -> {}).get(2, TimeUnit.SECONDS);

                // New lease via nativeDolby bypass toggle -> still reads refined serial 2/15!
                cC.setNativeDolby(true);
                laneC.submit(() -> {}).get(2, TimeUnit.SECONDS);
                cC.setNativeDolby(false);
                mgrC.level = 15;
                var s4 = cC.openStream(44100, 2, 2, cfg);
                check(s4 != null && s4.volumeState == s1.volumeState && prepareOnLane(cC, s4)
                                && s4.volume.value == 2 && mgrC.level == 2,
                        "P1-1: Dolby bypass lease rotation reads refined serial 2/15");
                // Explicit mute under refined serial persists across permission revoke+regrant!
                s4.playing = true;
                cC.setVolume(s4.volume, 0);
                await(() -> s4.volume.muted);
                appC.usb.authorized = false;
                cC.snapshot();
                await(() -> s4.released.get());
                laneC.submit(() -> {}).get(2, TimeUnit.SECONDS);
                appC.usb.authorized = true;
                mgrC.level = 15;
                var s5 = cC.openStream(44100, 2, 2, cfg);
                check(s5 != null && prepareOnLane(cC, s5) && s5.volume.muted && s5.volume.value == 0,
                        "P1-1: permission regrant on same attachment honors refined serial mute 0/15");
                cC.releaseStream(s5, false);
                laneC.submit(() -> {}).get(2, TimeUnit.SECONDS);

                // Case D (Review P1-3): Delayed system broadcast echo of capped auto-restore (8 -> 9) must NEVER
                // raise DAC to 10 or overwrite memory 12 -> 10, while a real subsequent 9 -> 10 user step STILL works!
                var memory = (com.excent.audioenhancer.usb.UsbDacVolumeCoordinator) field(cC, "dacVolumeMemory");
                check(memory.recordCommittedVolume(serialId,
                                com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.CommitSource.EXPLICIT_SLIDER,
                                memory.epoch(), 12, 15, false, null),
                        "P1-3: seed 12/15 for serialId");
                appC.usb.enumerated = false;
                invoke(cC, "handleRawDetach", new Class<?>[]{UsbDevice.class}, nullSerialDac);
                mgrC.outputs = new AudioDeviceInfo[0];
                cC.reconcilePorts(cC.routeGeneration(), mgrC.outputs);
                appC.usb.enumerated = true;
                invoke(cC, "handleRawAttach", new Class<?>[]{UsbDevice.class}, nullSerialDac);
                mgrC.outputs = new AudioDeviceInfo[]{new AudioDeviceInfo(11, 102)};
                // Unmute explicit cross-attach mute intent from s4 by using fresh controller on same store
                cC.close();
                laneC.awaitTermination(5, TimeUnit.SECONDS);
                cC = new UsbAudioDeviceController(rtC, () -> {});
                laneC = (ScheduledThreadPoolExecutor) field(cC, "lane");
                check(cC.startListening(), "P1-3 fresh controller listener");
                cC.acceptStreams(true);
                mgrC.ignoreStreamWrite = true;
                mgrC.level = 8;
                var s6 = cC.openStream(44100, 2, 2, cfg);
                check(s6 != null && prepareOnLane(cC, s6) && s6.volume.value == 9,
                        "P1-3: capped restore targets 9/15 while immediate readback stays 8");
                s6.playing = true;
                s6.allowWrites();
                var zero = java.nio.ByteBuffer.allocateDirect(16384);
                check(s6.write(zero, zero.remaining(), false) > 0, "P1-3: silence queued");
                await(() -> s6.started);
                INSTANCE.confirmTail();
                check(s6.head() > 0 && s6.transferred, "P1-3: transfer confirmed");
                // Delayed Android echo 8 -> 9 arrives with NO user key press!
                mgrC.level = 9;
                deliverVolumeBroadcast(appC, volumeChanged(8, 9));
                Thread.sleep(150);
                laneC.submit(() -> {}).get(2, TimeUnit.SECONDS);
                check(s6.volume.value == 9 && s6.volume.verified
                                && store.load().get(serialId.storageKey()).value() == 12,
                        "P1-3: delayed 8->9 echo updates baseline only, keeps DAC at 9 and memory at 12");
                // Duplicate echo 8 -> 9 still ignored
                deliverVolumeBroadcast(appC, volumeChanged(8, 9));
                Thread.sleep(120);
                laneC.submit(() -> {}).get(2, TimeUnit.SECONDS);
                check(s6.volume.value == 9 && store.load().get(serialId.storageKey()).value() == 12,
                        "P1-3: duplicate 8->9 broadcast ignored");
                // Real explicit user Volume UP 9 -> 10 STILL exceeds 60% cap and commits 10!
                mgrC.level = 10;
                deliverVolumeBroadcast(appC, volumeChanged(9, 10));
                await(() -> s6.volume.value == 10);
                check(store.load().get(serialId.storageKey()).value() == 10,
                        "P1-3: real user 9->10 after echo still raises above 60% cap and persists 10");
                cC.releaseStream(s6, false);
                laneC.submit(() -> {}).get(2, TimeUnit.SECONDS);
            } finally { cC.close(); laneC.awaitTermination(5, TimeUnit.SECONDS); }
        } finally {
            java.nio.file.Files.deleteIfExists(dir.resolve(com.excent.audioenhancer.usb.UsbDacVolumeStore.FILENAME));
            java.nio.file.Files.deleteIfExists(dir.resolve(com.excent.audioenhancer.usb.UsbDacVolumeStore.FILENAME + ".tmp"));
            java.nio.file.Files.deleteIfExists(dir);
        }
    }

    private static void pendingTailActualMute() throws Exception {
        Build.VERSION.SDK_INT=33;
        Application app=new Application();var manager=new AudioManager();app.routeManager=manager;
        manager.outputs=new AudioDeviceInfo[0];manager.level=13;
        var c=controller(app);check(c.startListening(),"pending startup tail fixture listener");
        c.acceptStreams(true);var lane=(ScheduledThreadPoolExecutor)field(c,"lane");
        try {
            var tail=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
            check(tail!=null&&prepareOnLane(c,tail)&&tail.volume.muted&&INSTANCE.level==0f,
                    "actual unknown initial route starts provisionally zero");
            tail.playing=true;tail.allowWrites();
            var zeros=java.nio.ByteBuffer.allocateDirect(16384);
            check(tail.write(zeros,zeros.remaining(),false)>0,"actual zero PCM queued");
            await(()->tail.started);
            long lease=tail.volumeLease;
            int drains=INSTANCE.drains;
            INSTANCE.holdDrain=true;
            try {
                c.releaseStream(tail,true);
                await(()->INSTANCE.drains>drains);
                check(c.owner()==null&&field(c,"connectedOwner")==tail,"real pending tail owner");
                int reads=manager.reads;
                manager.level=0;
                deliverVolumeBroadcast(app,volumeChanged(13,0));
                await(()-> {try{return manager.reads>reads && !(boolean)field(tail.volumeState,"pendingFirstProof");}
                            catch(Exception e){return false;}});
                check(tail.volume.muted&&INSTANCE.level==0f&&!c.explicitUsbMuteIntent(),
                        "tail actual system mute observed while gain already zero, no explicit persistence");
                INSTANCE.confirmTail();
            } finally {INSTANCE.holdDrain=false;}
            lane.submit(()->{}).get(2,TimeUnit.SECONDS);
            manager.outputs=new AudioDeviceInfo[]{new AudioDeviceInfo(11,101)};manager.level=13;
            var next=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
            check(next!=null&&next.volumeLease==lease&&prepareOnLane(c,next)&&next.volume.muted
                            &&INSTANCE.level==0f&&manager.level==13&&manager.streamWrites==0,
                    "actual tail system mute ended first-proof budget; same lease successor cannot auto-unlock");
            c.releaseStream(next,false);
        } finally {INSTANCE.holdDrain=false;c.close();lane.awaitTermination(5,TimeUnit.SECONDS);}
    }

    private static void tailAttenuationNextSameLease(int mode) throws Exception {
        Build.VERSION.SDK_INT=33;
        Application app=new Application();var manager=new AudioManager();app.routeManager=manager;
        manager.outputs=new AudioDeviceInfo[]{new AudioDeviceInfo(11,101)};manager.level=6;
        var c=controller(app);check(c.startListening(),"tail mute persistence listener");
        c.acceptStreams(true);var lane=(ScheduledThreadPoolExecutor)field(c,"lane");
        try {
            var tail=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
            check(tail!=null&&prepareOnLane(c,tail),"actual prior direct owner");
            tail.playing=true;tail.allowWrites();
            c.setVolume(tail.volume,6);await(()->tail.volume.value==6&&manager.level==6);
            var zeros=java.nio.ByteBuffer.allocateDirect(16384);
            check(tail.write(zeros,zeros.remaining(),false)>0,"actual synthetic PCM enters tail");
            await(()->tail.started);
            var oldView=tail.volume;
            int drains=INSTANCE.drains;int writes=manager.streamWrites;
            long generation=tail.volumeLease;
            INSTANCE.holdDrain=true;
            try {
                c.releaseStream(tail,true);
                await(()->INSTANCE.drains>drains);
                check(c.owner()==null&&field(c,"connectedOwner")==tail&&field(c,"drainingStream")==tail,
                        "actual connected draining owner and no active successor");
                int desired=mode==0?0:mode==1?3:2;
                if(mode==2) {
                    manager.level=2;
                    deliverVolumeBroadcast(app,volumeChanged(6,2));
                } else c.setVolume(oldView,desired);
                await(()->tail.volume!=null&&tail.volume.value==desired);
                check(mode==0 ? tail.volume.muted&&INSTANCE.level==0f
                        : !tail.volume.muted&&INSTANCE.level>0f&&INSTANCE.level<=((float)desired/15)*((float)desired/15)+1e-6f,
                        "actual tail gain applied");
                check(c.explicitUsbMuteIntent()== (mode==0)
                                &&manager.level==(mode==2?2:6)&&manager.streamWrites==writes,
                        "successful exact tail reduction does not write system stream or infer explicit mute");
                INSTANCE.confirmTail();
            } finally {INSTANCE.holdDrain=false;}
            lane.submit(()->{}).get(2,TimeUnit.SECONDS);
            var next=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
            check(next!=null&&next.volumeLease==generation&&next.volumeState==tail.volumeState,
                    "next actual track on same attachment and direct lease");
            int desired=mode==0?0:mode==1?3:2;
            check(prepareOnLane(c,next)&&next.volumeVerified&&next.volume.value==desired
                            &&next.volume.muted==(mode==0)&&next.volume.token!=oldView.token
                            &&INSTANCE.level<=((float)desired/15)*((float)desired/15)+1e-6f,
                    "same lease fresh track retains actual prior tail attenuation, no double reduction or positive jump");
            check(manager.level==(mode==2?2:6)&&manager.streamWrites==writes,
                    "next track does not restore old positive system gain");
            c.releaseStream(next,false);
        } finally {INSTANCE.holdDrain=false;c.close();lane.awaitTermination(5,TimeUnit.SECONDS);}
    }

    private static void physicalMutualExclusion() throws Exception {
        Build.VERSION.SDK_INT=34;
        Application app=new Application();app.routeManager=new AudioManager();
        var port=new AudioDeviceInfo(11,101);app.routeManager.outputs=new AudioDeviceInfo[]{port};
        var c=controller(app); check(c.startListening(),"physical mode compatibility fixture listener");
        try {
            var physical=c.captureSystemAttachment(port);
            var proof=c.captureIntendedRouteProof(port,physical);
            check(physical!=null&&proof!=null,"exact mode target");
            var raw=new Object();var raw2=new Object(); var bound=new Object();var bound2=new Object();
            check(c.reserveRawPlatform(raw)&&c.reserveRawPlatform(raw2),"same-mode multiple raw owners allowed");
            check(c.reserveMixerLease(physical,port)==null,"raw excludes mixer");
            check(!c.bindPort(c.routeGeneration(),proof,true,bound),"raw excludes system bound");
            c.releaseRawPlatform(raw);
            check(c.reserveMixerLease(physical,port)==null,"one raw owner still alive excludes mixer");
            c.releaseRawPlatform(raw2);
            var mixer=c.reserveMixerLease(physical,port);
            check(mixer!=null,"mixer after both prior raw owners retired");
            check(!c.reserveRawPlatform(raw),"mixer excludes raw");
            check(!c.bindPort(c.routeGeneration(),proof,true,bound),"mixer excludes bound");
            c.releaseMixerLease(mixer);
            check(c.bindPort(c.routeGeneration(),proof,true,bound)
                    &&c.bindPort(c.routeGeneration(),proof,true,bound2),"same-mode multiple bound owners allowed");
            check(c.reserveMixerLease(physical,port)==null,"system binding excludes mixer");
            check(!c.reserveRawPlatform(raw),"system binding excludes raw");
            c.releaseSystemLease(bound);
            check(c.reserveMixerLease(physical,port)==null,"one bound owner still alive excludes mixer");
            c.releaseSystemLease(bound2);
            mixer=c.reserveMixerLease(physical,port);
            check(mixer!=null,"mixer permitted only after both bound owners retired");
            c.releaseMixerLease(mixer);
        } finally {c.close();}
    }

    private static void mixerTransactions() throws Exception {
        Build.VERSION.SDK_INT=34;
        for (int scenario=0; scenario<6; scenario++) {
            Application app=new Application(); var manager=new AudioManager();app.routeManager=manager;
            var port=new AudioDeviceInfo(11,101); manager.outputs=new AudioDeviceInfo[]{port};
            var c=controller(app); check(c.startListening(),"mixer fixture listener");
            var runtime=(PluginContext)Proxy.newProxyInstance(PluginContext.class.getClassLoader(),
                    new Class<?>[]{PluginContext.class},(o,m,a)->m.getName().equals("getApplication")?app:null);
            var mixer=new UsbOutput34(runtime,c);
            var attr=new android.media.AudioAttributes(); var wanted=new android.media.AudioMixerAttributes();
            var req=UsbOutput34.class.getDeclaredMethod("requestMixerAttributes",android.media.AudioAttributes.class,
                    AudioDeviceInfo.class,android.media.AudioMixerAttributes.class);req.setAccessible(true);
            var restore=UsbOutput34.class.getDeclaredMethod("restore");restore.setAccessible(true);
            UsbDevice current=app.usb.getDeviceList().values().iterator().next();
            try {
                if(scenario==1) manager.duringMixerGet=()-> {
                    try {invoke(c,"handleRawDetach",new Class<?>[]{UsbDevice.class},current);}
                    catch(Exception e){throw new AssertionError(e);}
                };
                if(scenario==2) manager.duringMixerSet=()-> {
                    try {invoke(c,"handleRawDetach",new Class<?>[]{UsbDevice.class},current);}
                    catch(Exception e){throw new AssertionError(e);}
                    check(c.hasMixerLease(),"in-flight old invocation retains physical authority");
                    check(c.reserveMixerLease(c.captureAttachment(current),port)==null,"reentrant replacement admission rejected");
                };
                if(scenario==3) manager.refuseMixer=true;
                if(scenario==4) manager.throwMixer=true;
                boolean accepted=false;
                try {accepted=(boolean)req.invoke(mixer,attr,port,wanted);}
                catch(java.lang.reflect.InvocationTargetException ex) {
                    if(scenario!=3 && scenario!=4) throw ex;
                }
                if(scenario==1) {
                    check(!accepted&&manager.sets==0&&!c.hasMixerLease(),"old get retirement prevents actual set");
                    continue;
                }
                if(scenario<=0 || scenario==5) {
                    check(accepted&&manager.preference==wanted&&c.hasMixerLease(),"actual accepted request owned");
                    if(scenario==0) {
                        invoke(c,"handleRawDetach",new Class<?>[]{UsbDevice.class},current);
                    } else {
                        app.usb.enumerated=false;
                        invoke(c,"handleRawDetach",new Class<?>[]{UsbDevice.class},current);
                        manager.outputs=new AudioDeviceInfo[0]; // observed old port disappearance
                    }
                }
                manager.duringMixerSet=()->{};manager.refuseMixer=false;manager.throwMixer=false;
                boolean restored=true;
                try {restore.invoke(mixer);}
                catch(java.lang.reflect.InvocationTargetException expected){restored=false;}
                if(scenario==0 || scenario==2) {
                    check(!restored&&manager.clears==0&&manager.preference==wanted&&c.hasMixerLease(),
                            "ambiguous retirement never clears or acknowledges old preferred mixer");
                    check(mixer.whenOutputReleased(()->{}),"ambiguous mixer keeps release pending");
                } else if(scenario==5) {
                    check(restored&&!c.hasMixerLease()&&manager.clears==0,"confirmed physical+port absence permits old cleanup");
                } else {
                    check(!accepted&&restored&&manager.preference==null&&!c.hasMixerLease(),
                            "false/throw after applied effect reconciles old preference before release");
                }
            } finally {c.close();}
        }
        Build.VERSION.SDK_INT=33;
    }

    public static void main(String[] args) throws Exception {
        Build.VERSION.SDK_INT=33;
        Application app=new Application();app.routeManager=new AudioManager();
        var oldPort=new AudioDeviceInfo(11,101);
        app.routeManager.outputs=new AudioDeviceInfo[]{oldPort};
        var c=controller(app);
        var lane=(ScheduledThreadPoolExecutor)field(c,"lane");
        try {
            // Actual receiver-registration method with injected partial failure.
            app.failReceiverRegistration=true;
            check(!c.startListening()&&!c.listenerReady(),"registration failure must not admit");
            check(app.usbReceiver==null&&app.unregisterReceiverCalls>0,"rollback partial registration");
            c.acceptStreams(true);
            check(c.openStream(44100,2,2,UsbExclusiveConfig.defaults())==null,"no open without authoritative listener");
            app.failReceiverRegistration=false;
            check(c.startListening()&&c.listenerReady(),"explicit successful retry");
            check(c.openStream(44100,2,2,UsbExclusiveConfig.defaults())==null,"observer-only start");
            c.acceptStreams(true);
            var dev=app.usb.getDeviceList().values().iterator().next();
            var old=c.captureAttachment(dev);
            check(old!=null&&c.validAttachment(old),"initial immutable permission-bound attachment");
            app.usb.authorized=false;
            check(!c.validAttachment(old)&&c.validSystemAttachment(old),"permission loss preserves physical epoch");
            check(!c.retiredAttachment(old),"temporary permission loss does not retire");
            app.usb.enumerated=false;
            check(!c.validSystemAttachment(old)&&!c.retiredAttachment(old),"temporarily absent enumeration is not detach");
            app.usb.enumerated=true;
            check(old.equals(c.captureSystemAttachment(oldPort)),"system mixer identity without host permission");
            var proof = c.captureIntendedRouteProof(oldPort, old);
            check(proof != null && c.validRouteProof(proof, java.util.List.of(oldPort)), "exact intended and actual singleton route");
            var swappedAddress = new AudioDeviceInfo(11,101,"Mock DAC","/dev/bus/usb/001/008");
            check(!c.validRouteProof(proof, java.util.List.of(swappedAddress)), "same id different address not route proof");
            check(!c.validRouteProof(proof, java.util.List.of(oldPort, swappedAddress)), "compound actual routes not proof");
            check(!c.validRouteProof(proof, java.util.List.of()), "missing actual route not proof");
            // Two DACs have identical display names. Only the exact port path
            // selects an attachment, never the label or the enumeration count.
            app.usb.extra=new UsbDevice(){@Override public int getDeviceId(){return 8;}};
            var otherPort=new AudioDeviceInfo(11,102,"Mock DAC","/dev/bus/usb/001/008");
            var aliasPort=new AudioDeviceInfo(11,104,"Mock DAC","card=1;device=0");
            app.routeManager.outputs=new AudioDeviceInfo[]{oldPort,otherPort,aliasPort};
            var other=c.captureSystemAttachment(otherPort);
            check(other!=null&&other.deviceId==8&&!other.equals(old),"same name distinct exact DAC");
            check(c.captureSystemAttachment(aliasPort)==null,"same name ALSA alias cannot prove physical identity");
            check(old.equals(c.captureSystemAttachment(oldPort)),"two DACs don't change old exact authority");
            app.usb.extra=null;
            app.routeManager.outputs=new AudioDeviceInfo[]{oldPort};
            app.usb.authorized=true;
            check(c.validAttachment(old)&&old.equals(c.captureAttachment(dev)),"same attachment permission regrant");
            // Raw physical detach and true reattach at the same usbfs ID/path.
            app.usb.enumerated=false;
            invoke(c,"handleRawDetach",new Class<?>[]{UsbDevice.class},dev);
            check(!c.validAttachment(old)&&!c.validSystemAttachment(old),"detach invalidates old immutable token");
            app.usb.replacement=new UsbDevice();app.usb.enumerated=true;
            invoke(c,"handleRawAttach",new Class<?>[]{UsbDevice.class},app.usb.replacement);
            var fresh=c.captureAttachment(app.usb.replacement);
            check(fresh!=null&&!fresh.equals(old)&&!c.validAttachment(old),"same ID/path new epoch cannot revive old owner");
            check(c.captureSystemAttachment(oldPort)==null,"still-visible old port is retired");
            check(c.retiredAttachment(old) && !c.retiredAttachment(fresh),"old epoch only retired");
            app.routeManager.outputs=new AudioDeviceInfo[0];
            check(c.reconcilePorts(c.routeGeneration(),app.routeManager.outputs),"observed old port disappearance");
            var newPort=new AudioDeviceInfo(11,103);
            app.routeManager.outputs=new AudioDeviceInfo[]{newPort};
            check(c.reconcilePorts(c.routeGeneration(),app.routeManager.outputs),"new port snapshot verified");
            check(fresh.equals(c.captureSystemAttachment(newPort)),"new physical port binds only fresh token");
            invoke(c,"handleDetached",new Class<?>[]{int.class,UsbDevice.class,long.class},7,dev,old.epoch);
            check(c.validAttachment(fresh),"stale captured internal detach cannot invalidate replacement");
            invoke(c,"revokeOutput",new Class<?>[]{UsbAudioDeviceController.Attachment.class},old);
            check(c.validAttachment(fresh),"old permission-query result cannot revoke new attachment");
            check(!c.validRouteProof(proof, java.util.List.of(oldPort)), "old route proof cannot outlive its epoch");
            // Raw delayed detach is ambiguous if exact device still enumerated: invalidate old authority,
            // but do not assert that current replacement physically detached.
            invoke(c,"handleRawDetach",new Class<?>[]{UsbDevice.class},dev);
            check(!c.validAttachment(fresh),"ambiguous raw detach retires old authority");
            var current=c.captureAttachment(app.usb.replacement);
            check(current!=null&&!current.equals(fresh),"explicit new admission requires fresh generation");
            // Native receipt stays pending beyond old 2-second cap. Use actual controller close path.
            var stream=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
            check(stream!=null,"new direct reservation");
            invoke(c,"revokeOutput",new Class<?>[]{UsbAudioDeviceController.Attachment.class},fresh);
            check(c.owner()==stream&&!stream.failed,"stale denial of retired attachment cannot revoke live replacement");
            invoke(c,"revokeOutput",new Class<?>[]{UsbAudioDeviceController.Attachment.class},current);
            check(c.owner()==stream&&!stream.failed,"stale denial on regrant cannot revoke live permission");
            var queryA=c.beginPermissionQuery(current);
            var queryB=c.beginPermissionQuery(current);
            app.usb.authorized=false;
            c.finishPermissionQuery(queryA,false); // newer query is still outstanding
            check(c.owner()==stream&&!stream.failed,"superseded permission query cannot revoke even with current denial");
            app.usb.authorized=true;
            c.finishPermissionQuery(queryB,true);
            check(c.owner()==stream&&!stream.failed,"newest grant supersedes stale denial");
            var fd=new UsbDeviceConnection();
            stream.connection=fd;
            stream.handle=INSTANCE.open(fd,44100,2,16,2);
            INSTANCE.forcedCloseStatus=1;
            c.releaseStream(stream,false);
            lane.submit(()->{}).get(2,TimeUnit.SECONDS);
            Thread.sleep(2250);
            check(c.closeInProgress()&&!fd.closed&&!stream.released.get(),"late pending receipt remains guarded");
            check(c.closeWaitStatus()!=null&&c.closeWaitStatus().contains("自动重查"),"visible long pending close reason");
            INSTANCE.forcedCloseStatus=2; // late exact native confirmation; no direct retryClose invocation
            await(()->stream.released.get());
            check(fd.closed&&!c.closeInProgress()&&!c.routeQuarantined(),"automatic late receipt consumed");
            // UNKNOWN must be retried through idempotent native close, not auto-admitted.
            var next=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
            check(next!=null,"new admission only after receipt");
            var fd2=new UsbDeviceConnection();
            next.connection=fd2;next.handle=INSTANCE.open(fd2,44100,2,16,2);
            INSTANCE.forcedCloseStatus=0;
            c.releaseStream(next,false);
            lane.submit(()->{}).get(2,TimeUnit.SECONDS);
            check(c.closeInProgress()&&!fd2.closed,"unknown retained");
            INSTANCE.forcedCloseStatus=2;c.requestCloseReconcile();
            await(()->next.released.get());
            check(fd2.closed&&!c.closeInProgress(),"explicit reconcile consumes safe receipt");
            // The old ID has been reused. Even if enumeration now disappears
            // during rebind, a raw late event cannot certify the current FD unplug.
            var rebind=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
            check(rebind!=null,"current direct reservation before ambiguous detach");
            var fd3=new UsbDeviceConnection();
            rebind.connection=fd3;rebind.handle=INSTANCE.open(fd3,44100,2,16,2);
            app.usb.enumerated=false;
            invoke(c,"handleRawDetach",new Class<?>[]{UsbDevice.class},dev);
            await(()->rebind.released.get());
            check(!rebind.detached&&fd3.closed,"ambiguous reused ID did not falsely certify native detach");
            app.usb.enumerated=true;
            c.stopListening();
            check(!c.listenerReady()&&!c.validAttachment(current),"observer shutdown invalidates token");
        } finally {
            INSTANCE.forcedCloseStatus=2;c.close();
            check(lane.awaitTermination(6,TimeUnit.SECONDS),"cleanup termination");
        }
        // Real Android ALSA USB volume linkage (card=X;device=Y;), dual-interface same card,
        // multi-DAC rejection, API 28-32 fallback, and RECEIVER_EXPORTED vs RECEIVER_NOT_EXPORTED flags.
        alsaVolumeLinkageAndReceiverFlags();
        mixerTransactions();
        volumeFingerprint();
        firstGainAndTrackLease();
        delayedNumericVolumeBroadcast();
        hardwareStepPause();
        unknownAndCoarseVolume();
        deferredFirstProof();
        dacVolumeMemory();
        trackChangeDescriptorGlitchDoesNotRaiseVolume();
        pendingTailActualMute();
        pendingFirstProofExplicitMuteRace();
        for(int mode=0;mode<3;mode++) tailAttenuationNextSameLease(mode);
        physicalMutualExclusion();
        concurrentClose(false);
        for(int i=0;i<8;i++) concurrentClose(true);
        for(int i=0;i<4;i++) parkedOwnership(false,false);
        parkedOwnership(true,false);
        parkedOwnership(false,true);
        System.out.println("USB attachment/receipt checks: "+checks);
    }
}
