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
                    && stream.volume.value == 12 && manager.level == 12 && manager.streamWrites == 0,
                    "single real-Android ALSA USB DAC (card=1;device=0;) links 1:1 to STREAM_MUSIC without startup clamp");

            // Hardware volume key UP/DOWN/MUTE broadcasts and AE slider control DAC volume bidirectionally.
            stream.playing = true;
            stream.allowWrites();
            var pcm = java.nio.ByteBuffer.allocateDirect(16384);
            check(stream.write(pcm, pcm.remaining(), false) > 0, "ALSA test PCM write");
            await(() -> stream.started);
            INSTANCE.confirmTail();
            check(stream.head() > 0 && stream.transferred, "ALSA test PCM transferred");
            manager.level = 14;
            deliverVolumeBroadcast(app, volumeChanged(12, 14));
            await(() -> stream.volume.value == 14);
            manager.level = 0;
            deliverVolumeBroadcast(app, volumeChanged(14, 0));
            await(() -> stream.volume.value == 0 && stream.volume.muted);
            manager.level = 6;
            deliverVolumeBroadcast(app, volumeChanged(0, 6));
            await(() -> stream.volume.value == 6 && !stream.volume.muted);
            c.setVolume(stream.volume, 9);
            await(() -> stream.volume.value == 9 && manager.level == 9);
            check(manager.streamWrites == 1, "AE slider writes directly to Android AudioManager");

            // Single DAC exposing both TYPE_USB_DEVICE and TYPE_USB_HEADSET on the same ALSA card=1 stays linked.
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

            // Android 9-12 (API 31) and Android 8.1 (API 27, pre-getAddress) link sole USB DAC cleanly.
            Build.VERSION.SDK_INT = 31;
            dualAudio.outputs = new AudioDeviceInfo[]{
                    new AudioDeviceInfo(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, 1, "Speaker", ""),
                    alsaHeadset};
            var legacyRead = dualMedia.read();
            check(legacyRead.usable() && legacyRead.writable, "API 31 sole ALSA USB DAC links cleanly");
            Build.VERSION.SDK_INT = 27;
            var api27Read = dualMedia.read();
            check(api27Read.usable() && api27Read.writable, "API 27 pre-getAddress sole USB DAC links cleanly");
            Build.VERSION.SDK_INT = 31;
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
        check(manager.streamWrites==0&&stream.volume.value==15,"speaker route adopted 1:1 with zero startup writes");
        manager.level=3;
        var initial=volume.read();
        check(initial.usable()&&initial.writable,"local speaker route is writable for 1.5.5-style bidirectional absolute linkage");
        volume.write(7,initial,()->true);
        check(manager.level==7&&manager.streamWrites==1,"bidirectional absolute write succeeds on local speaker route");
        var wired=new AudioDeviceInfo(AudioDeviceInfo.TYPE_WIRED_HEADSET,105,"Wired","wired-A");
        manager.outputs=new AudioDeviceInfo[]{wired};manager.level=6;
        var wiredRead=volume.read();
        check(wiredRead.usable()&&wiredRead.writable&&"有线耳机".equals(wiredRead.target),"local wired route is writable");
        var changed=new AudioDeviceInfo(2,101,"Speaker","speaker-B");
        manager.outputs=new AudioDeviceInfo[]{changed};manager.level=14;
        var later=volume.read();
        check(!later.sameRoute(initial),"same media type/id different address invalidates fingerprint");
        boolean staleRefused=false;
        try {volume.write(10,initial,()->true);}catch(IllegalStateException expected){staleRefused=true;}
        check(staleRefused&&manager.level==14&&manager.streamWrites==1,"stale route fingerprint write refused");
        manager.outputs=new AudioDeviceInfo[]{original};manager.level=3;
        var returned=volume.read();
        var epoch=(java.util.concurrent.atomic.AtomicLong)field(c,"mediaVolumeEpoch");
        epoch.incrementAndGet();manager.level=14;
        var reappeared=volume.read();
        check(!reappeared.sameRoute(returned),"A→B→A observed route epoch invalidates same address");
        manager.outputs=new AudioDeviceInfo[]{original,changed};
        check(!volume.read().usable(),"compound route cannot authorize volume write");
        var bt=new AudioDeviceInfo(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,106,"BT","AA:BB");
        manager.outputs=new AudioDeviceInfo[]{bt};
        check(!volume.read().usable()&&!volume.read().writable,"Bluetooth A2DP route never links to USB DAC");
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
        check(manager.level==2&&manager.streamWrites==2,"exact current DAC explicit write");
        app.usb.authorized=false;
        check(!volume.read().usable(),"permission loss invalidates direct volume route");
        try {volume.write(15,exact,()->true);throw new AssertionError("revoked write accepted");}catch(IllegalStateException expected){}
        check(manager.streamWrites==2,"revoked route does not write");
        app.usb.authorized=true;
        c.close();var lane=(ScheduledThreadPoolExecutor)field(c,"lane");check(lane.awaitTermination(5,TimeUnit.SECONDS),"volume fixture closes");
    }

    private static void firstGainAndTrackLease() throws Exception {
        Build.VERSION.SDK_INT=33;
        Application app=new Application();var manager=new AudioManager();app.routeManager=manager;
        manager.outputs=new AudioDeviceInfo[]{new AudioDeviceInfo(11,101)};manager.level=11;
        var c=controller(app);check(c.startListening(),"track lease fixture listener");c.acceptStreams(true);
        var lane=(ScheduledThreadPoolExecutor)field(c,"lane");
        var first=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
        check(first!=null&&prepareOnLane(c,first),"initial native handle verified");
        check(INSTANCE.firstGain==0f&&INSTANCE.gainAtPrepare==0f&&INSTANCE.gainAtReport==0f,"first gain muted through prepare and report");
        check(first.volume.value==11&&!first.volume.muted&&manager.level==11&&manager.streamWrites==0,
                "linked route adopts current STREAM_MUSIC directly with zero startup writes");
        first.playing=true;
        c.setVolume(first.volume,4);
        await(()->first.volume.value==4&&manager.level==4);
        int writes=manager.streamWrites;
        long lease=first.volumeLease;
        var oldView=first.volume;
        c.releaseStream(first,false);
        lane.submit(()->{}).get(2,TimeUnit.SECONDS);
        var second=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
        check(second!=null&&prepareOnLane(c,second),"same attachment next track prepare");
        check(second.volumeLease==lease&&second.volumeState==first.volumeState&&second.volume.value==4
                &&second.volume.token!=oldView.token&&manager.streamWrites==writes,"same lease track preserves level, rotates gesture, no extra write");
        second.playing=true;
        // Old queued token cannot affect new stream.
        c.setVolume(oldView,15);
        lane.submit(()->{}).get(2,TimeUnit.SECONDS);
        check(second.volume.value==4&&manager.streamWrites==writes,"retired track gesture has no effect");
        c.releaseStream(second,false);
        lane.submit(()->{}).get(2,TimeUnit.SECONDS);
        c.acceptStreams(false);
        lane.submit(()->{}).get(2,TimeUnit.SECONDS);
        c.acceptStreams(true);manager.level=13;
        var third=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
        check(third!=null&&prepareOnLane(c,third),"new direct lease prepares");
        check(third.volumeLease!=lease&&third.volume.value==13&&manager.level==13&&manager.streamWrites==writes,
                "new direct lease adopts current STREAM_MUSIC directly without clamping to 1");
        third.playing=true;c.setVolume(third.volume,0);await(()->third.volume.muted&&manager.level==0);
        var muteToken=third.volume.token;
        c.releaseStream(third,false);lane.submit(()->{}).get(2,TimeUnit.SECONDS);
        var fourth=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
        check(fourth!=null&&prepareOnLane(c,fourth)&&fourth.volume.muted&&fourth.volume.token!=muteToken,
                "muted STREAM_MUSIC persists across same attachment track");
        c.releaseStream(fourth,false);lane.submit(()->{}).get(2,TimeUnit.SECONDS);
        app.usb.authorized=false;
        c.snapshot();
        app.usb.authorized=true;manager.level=9;
        var afterPermission=c.openStream(44100,2,2,UsbExclusiveConfig.defaults());
        check(afterPermission!=null&&prepareOnLane(c,afterPermission)&&afterPermission.volume.value==9
                        &&afterPermission.volumeState==fourth.volumeState&&afterPermission.volumeLease!=fourth.volumeLease,
                "permission regrant rotates lease and syncs directly to current STREAM_MUSIC");
        c.releaseStream(afterPermission,false);lane.submit(()->{}).get(2,TimeUnit.SECONDS);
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

    private static void backgroundAbsoluteLinkageAndZeroRecovery() throws Exception {
        Build.VERSION.SDK_INT = 34;
        Application app = new Application();
        var manager = new AudioManager();
        app.routeManager = manager;
        // Real Android + libusb detaching kernel snd-usb-audio routes STREAM_MUSIC to built-in speaker;
        // Xiaomi HyperOS exposes a 150-step fine volume scale where 1 button press jumps 10 steps.
        var speaker = new AudioDeviceInfo(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, 301, "Speaker", "media-speaker");
        var wired = new AudioDeviceInfo(AudioDeviceInfo.TYPE_WIRED_HEADSET, 302, "Wired", "wired-jack");
        manager.outputs = new AudioDeviceInfo[]{speaker};
        manager.maxVolume = 150;
        manager.level = 50;
        var c = controller(app);
        check(c.startListening(), "background absolute linkage listener");
        c.acceptStreams(true);
        var lane = (ScheduledThreadPoolExecutor) field(c, "lane");
        INSTANCE.hardwareSupported = true;
        try {
            var s = c.openStream(44100, 2, 2, new UsbExclusiveConfig(true, UsbExclusiveConfig.DEFAULT_BUFFER_MS));
            check(s != null && prepareOnLane(c, s) && s.hardwareVolumeActive,
                    "HyperOS speaker-routed USB exclusive stream prepares with hardware volume");
            check(s.volume.following && s.volume.verified && s.volume.value == 50 && s.volume.max == 150
                            && "扬声器".equals(s.volume.target) && manager.streamWrites == 0,
                    "startup adopts 50/150 directly on speaker route with zero startup writes");
            s.playing = true;
            s.allowWrites();
            var zero = java.nio.ByteBuffer.allocateDirect(16384);
            check(s.write(zero, zero.remaining(), false) > 0, "PCM queued before background screen-off");
            await(() -> s.started);
            INSTANCE.confirmTail();

            // Enter screen-off background mode.
            deliverVolumeBroadcast(app, new android.content.Intent("android.intent.action.SCREEN_OFF"));
            var sampleMethod = UsbAudioDeviceController.class.getDeclaredMethod("sample", s.getClass());
            sampleMethod.setAccessible(true);

            // 1. Background upward adjustment with throttled/missing broadcasts: periodic 350ms sample() MUST raise volume!
            manager.level = 90;
            lane.submit(() -> { sampleMethod.invoke(c, s); return true; }).get(2, TimeUnit.SECONDS);
            check(s.volume.value == 90 && !s.volume.muted && s.hardwareVolumeActive && !s.failed,
                    "background periodic sample() raises volume 50->90 without needing broadcasts");

            // 2. Background turn down to 0 (mute) then HyperOS 0->10 jump accompanied by STREAM_MUTE_CHANGED_ACTION burst:
            // must NEVER get stuck at 0!
            manager.level = 0;
            deliverVolumeBroadcast(app, volumeChanged(90, 0));
            deliverVolumeBroadcast(app, new android.content.Intent("android.media.STREAM_MUTE_CHANGED_ACTION"));
            await(() -> s.volume.muted && s.volume.value == 0 && !s.hardwareVolumeActive && s.systemGain == 0f);

            int pausesBeforeUnmute = INSTANCE.pauses;
            manager.level = 10;
            deliverVolumeBroadcast(app, volumeChanged(0, 10));
            deliverVolumeBroadcast(app, new android.content.Intent("android.media.STREAM_MUTE_CHANGED_ACTION"));
            await(() -> s.volume.value == 10 && !s.volume.muted && s.hardwareVolumeActive && s.started);
            check(INSTANCE.pauses > pausesBeforeUnmute && !s.failed && !c.explicitUsbMuteIntent(),
                    "background 0->10 jump with STREAM_MUTE_CHANGED_ACTION burst recovers cleanly from 0");

            // 3. Explicit slider mute to 0 followed by background hardware-key poll 0->25 (zero broadcasts):
            // must also recover cleanly from 0 and clear explicitUsbMuteIntent!
            c.setVolume(s.volume, 0);
            await(() -> s.volume.muted && s.volume.value == 0 && manager.level == 0 && c.explicitUsbMuteIntent());
            manager.level = 25;
            lane.submit(() -> { sampleMethod.invoke(c, s); return true; }).get(2, TimeUnit.SECONDS);
            check(s.volume.value == 25 && !s.volume.muted && s.hardwareVolumeActive && s.started
                            && !c.explicitUsbMuteIntent() && !s.failed,
                    "background poll alone recovers 0->25 after explicit mute");

            // 4. AE slider 0->40 while Android latches stream mute across setStreamVolume (stickyMute):
            // UsbMediaVolume.write must issue ADJUST_UNMUTE so volume cannot stay trapped at 0!
            c.setVolume(s.volume, 0);
            await(() -> s.volume.muted && manager.level == 0);
            manager.stickyMute = true;
            c.setVolume(s.volume, 40);
            await(() -> s.volume.value == 40 && !s.volume.muted && s.hardwareVolumeActive);
            check(manager.level == 40 && !manager.isStreamMute(AudioManager.STREAM_MUSIC) && manager.unmuteAdjusts == 1,
                    "AE slider 0->40 issues ADJUST_UNMUTE when Android stream mute remains latched");
            manager.stickyMute = false;

            // 5. Route change (STREAM_DEVICES_CHANGED_ACTION) arriving mid-hardware-volume write must NOT fail stream,
            // and must reconcile 1:1 to the new route's absolute volume!
            var entered = new java.util.concurrent.CountDownLatch(1);
            var resume = new java.util.concurrent.CountDownLatch(1);
            INSTANCE.duringHardwareSet = () -> {
                entered.countDown();
                try { resume.await(3, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            };
            try {
                c.setVolume(s.volume, 60);
                check(entered.await(2, TimeUnit.SECONDS), "entered hardware set before route change");
                manager.outputs = new AudioDeviceInfo[]{wired};
                manager.maxVolume = 15;
                manager.level = 12;
                deliverVolumeBroadcast(app, new android.content.Intent("android.media.STREAM_DEVICES_CHANGED_ACTION"));
                resume.countDown();
                await(() -> s.volume != null && s.volume.value == 12 && s.volume.max == 15
                        && "有线耳机".equals(s.volume.target));
                check(!s.failed && c.owner() == s && s.playing,
                        "route change mid-hardware-volume write keeps stream alive and adopts new route 12/15");
            } finally {
                INSTANCE.duringHardwareSet = () -> {};
                resume.countDown();
            }
        } finally {
            c.close();
            lane.awaitTermination(5, TimeUnit.SECONDS);
            INSTANCE.hardwareSupported = false;
            Build.VERSION.SDK_INT = 33;
        }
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
            var levelMethod = UsbAudioDeviceController.class.getDeclaredMethod(
                    "level", s2.getClass(), UsbVolume.View.class, int.class, boolean.class);
            levelMethod.setAccessible(true);
            // Quiet background polls within the 15s steady-state interval must NOT hammer EP0 GET_CUR every second!
            s2.gain.hardwareVerified(System.nanoTime() - 2_000_000_000L);
            boolean quietOk = lane.submit(() -> (Boolean) levelMethod.invoke(c, s2, null, 0, false)).get(2, TimeUnit.SECONDS);
            check(quietOk && INSTANCE.hardwareSets == setsBeforeRetry && s2.hardwareVolumeActive,
                    "steady-state 2s background poll avoids redundant synchronous EP0 hardware readback");
            INSTANCE.hardwareFailRemaining = 1; // transient 300ms timeout on first GET_CUR; second SET_CUR+GET_CUR succeeds!
            s2.gain.hardwareVerified(System.nanoTime()
                    - com.excent.audioenhancer.usb.model.UsbVolumeSafetyStateMachine.HARDWARE_VERIFY_INTERVAL_NS - 1_000_000_000L);
            boolean retryOk = lane.submit(() -> (Boolean) levelMethod.invoke(c, s2, null, 0, false)).get(2, TimeUnit.SECONDS);
            check(retryOk && !s2.failed && s2.hardwareVolumeActive && !INSTANCE.focusMuted
                            && INSTANCE.hardwareSets == setsBeforeRetry + 2 && INSTANCE.hardwareRestores == restoresBeforeRetry,
                    "transient periodic hardware volume glitch recovers via one muted retry and unmutes safely");

            // P1 #4B: Persistent hardware-volume verification failure with queued frames MUST NOT call restoreHardwareVolume,
            // marks attachment hardware-faulted, and allows rebuilt stream to resume safely in software volume mode!
            int restoresBeforeFail = INSTANCE.hardwareRestores;
            INSTANCE.hardwareFailRemaining = 10;
            s2.gain.hardwareVerified(System.nanoTime()
                    - com.excent.audioenhancer.usb.model.UsbVolumeSafetyStateMachine.HARDWARE_VERIFY_INTERVAL_NS - 1_000_000_000L);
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
        Build.VERSION.SDK_INT = 33;
        for (int mode = 0; mode < 3; mode++) {
            Application app = new Application();
            var manager = new AudioManager();
            app.routeManager = manager;
            manager.outputs = mode == 0 ? new AudioDeviceInfo[0] : new AudioDeviceInfo[]{new AudioDeviceInfo(11, 101)};
            manager.level = mode == 2 ? 1 : 14;
            manager.maxVolume = mode == 2 ? 1 : 15;
            manager.readVolumeError = mode == 1;
            var c = controller(app);
            check(c.startListening(), "unknown/coarse fixture listener");
            c.acceptStreams(true);
            var lane = (ScheduledThreadPoolExecutor) field(c, "lane");
            try {
                var s = c.openStream(44100, 2, 2, UsbExclusiveConfig.defaults());
                check(s != null && prepareOnLane(c, s), "verified physical owner with uncertain or coarse platform scale");
                check(manager.streamWrites == 0, "no system write for unknown or coarse scale");
                if (mode == 2) {
                    check(s.volume.following && s.volume.value == 1 && s.volume.max == 1,
                            "coarse 0..1 system scale links 1/1 directly");
                    s.playing = true;
                    manager.level = 0;
                    deliverVolumeBroadcast(app, volumeChanged(1, 0));
                    await(() -> s.volume.muted && s.volume.value == 0);
                    manager.level = 1;
                    deliverVolumeBroadcast(app, volumeChanged(0, 1));
                    await(() -> !s.volume.muted && s.volume.value == 1);
                } else {
                    check(!s.volume.following && s.volume.value == 20 && s.volume.max == 100 && !c.explicitUsbMuteIntent(),
                            "unknown/unreadable route falls back to 20% local slider without writing system");
                    s.playing = true;
                    if (mode == 0) {
                        var bt = new AudioDeviceInfo(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, 401, "BT", "AA:BB");
                        manager.outputs = new AudioDeviceInfo[]{bt};
                        deliverVolumeBroadcast(app, new android.content.Intent("android.media.STREAM_DEVICES_CHANGED_ACTION"));
                        pollVolume(c, lane);
                        c.setVolume(s.volume, 35);
                        await(() -> s.volume.value == 35);
                        check(manager.level == 14 && manager.streamWrites == 0,
                                "local slider while Bluetooth route active never touches Bluetooth volume");
                    }
                    manager.readVolumeError = false;
                    manager.outputs = new AudioDeviceInfo[]{new AudioDeviceInfo(2, 201, "Speaker", "media-speaker")};
                    manager.level = 9;
                    deliverVolumeBroadcast(app, new android.content.Intent("android.media.STREAM_DEVICES_CHANGED_ACTION"));
                    pollVolume(c, lane);
                    check(s.volume.following && s.volume.verified && s.volume.value == 9 && s.volume.max == 15
                                    && manager.streamWrites == 0,
                            "recovering to local route switches automatically to 1:1 absolute STREAM_MUSIC linkage");
                }
            } finally {
                c.close();
                lane.awaitTermination(5, TimeUnit.SECONDS);
            }
        }
    }

    private static void pollVolume(UsbAudioDeviceController c, ScheduledThreadPoolExecutor lane) throws Exception {
        var hint = c.getClass().getDeclaredMethod("volumeHint");
        hint.setAccessible(true);
        hint.invoke(c);
        // Existing mailbox runs at 12 ms; a later lane marker observes its completion.
        lane.schedule(() -> {}, 40, TimeUnit.MILLISECONDS).get(2, TimeUnit.SECONDS);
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
        var cDac = new UsbDevice(0x1234, 0x5678, "C003", "Mock DAC");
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
            check(defaults.systemVolumeLink, "systemVolumeLink enabled by default");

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
                UsbAudioDeviceController.ActiveStream connect(UsbDevice dac, int systemLevel, boolean delayed) throws Exception {
                    if (!app.usb.enumerated) {
                        app.usb.replacement = dac;
                        app.usb.enumerated = true;
                        invoke(c, "handleRawAttach", new Class<?>[]{UsbDevice.class}, dac);
                        manager.outputs = new AudioDeviceInfo[]{new AudioDeviceInfo(11, ++port)};
                    }
                    manager.level = systemLevel;
                    manager.readVolumeError = delayed;
                    var s = c.openStream(44100, 2, 2, plugin.usbExclusiveConfig());
                    check(s != null && prepareOnLane(c, s), "verified hotplug " + dac.getSerialNumber());
                    s.playing = true;
                    if (delayed) {
                        check(!s.volume.following && s.volume.value == 20 && manager.level == systemLevel,
                                "temporary read failure uses 20% local fallback without touching system");
                        manager.readVolumeError = false;
                        pollVolume(c, lane);
                    }
                    return s;
                }
                void play(UsbAudioDeviceController.ActiveStream s) throws Exception {
                    s.allowWrites();
                    var pcm = java.nio.ByteBuffer.allocateDirect(16384);
                    check(s.write(pcm, pcm.remaining(), false) > 0, "queued synthetic PCM");
                    await(() -> s.started);
                }
                void saved(String serial, int level, int scaleMax) {
                    var saved = store.load().get("sn:1234:5678:" + serial);
                    check(saved != null && saved.value() == level && saved.max() == scaleMax && saved.muted() == (level == 0),
                            "persisted " + serial + " at " + level + "/" + scaleMax);
                }
            }
            var hot = new Hotplug();
            var first = hot.connect(a, 13, false);
            check(first.volume.following && first.volume.verified && first.volume.value == 13 && store.count() == 0,
                    "linked A adopts STREAM_MUSIC=13/15 directly without startup drop");
            plugin.setUsbExclusiveVolume(first.volume, 12);
            await(() -> first.volume.value == 12 && manager.level == 12);
            hot.saved("A001", 12, 15);
            var stale = first.volume;
            hot.play(first);
            INSTANCE.holdDrain = true;
            int drains = INSTANCE.drains;
            c.releaseStream(first, true);
            await(() -> INSTANCE.drains > drains);
            plugin.setUsbExclusiveVolume(stale, 3);
            await(() -> first.volume.value == 3);
            hot.saved("A001", 12, 15);
            hot.unplug();
            INSTANCE.holdDrain = false;

            var second = hot.connect(b, 5, true);
            plugin.setUsbExclusiveVolume(stale, 15);
            pollVolume(c, lane);
            check(second.volume.value == 5 && store.count() == 1, "linked B syncs to STREAM_MUSIC=5/15, ignores stale A token");
            hot.play(second);
            INSTANCE.confirmTail();
            manager.level = 0;
            deliverVolumeBroadcast(app, volumeChanged(5, 0));
            await(() -> second.volume.muted);
            manager.level = 11;
            deliverVolumeBroadcast(app, volumeChanged(0, 11));
            await(() -> second.volume.value == 11 && !second.volume.muted);
            hot.unplug();

            // Turning off systemVolumeLink switches live to independent 0..100% slider, ignores system broadcasts,
            // and restores uncapped per-DAC remembered levels across hotplugs.
            var unlinkedA = hot.connect(a, 15, false);
            plugin.updateUsbExclusiveConfig(defaults.withSystemVolumeLink(false));
            await(() -> unlinkedA.volume != null && !unlinkedA.volume.following && unlinkedA.volume.max == 100);
            int writesBeforeUnlinked = manager.streamWrites;
            plugin.setUsbExclusiveVolume(unlinkedA.volume, 85);
            await(() -> unlinkedA.volume.value == 85);
            hot.saved("A001", 85, 100);
            check(manager.streamWrites == writesBeforeUnlinked, "unlinked slider never writes Android AudioManager");
            manager.level = 0;
            deliverVolumeBroadcast(app, volumeChanged(15, 0));
            lane.submit(() -> {}).get(3, TimeUnit.SECONDS);
            check(unlinkedA.volume.value == 85 && !unlinkedA.volume.muted, "unlinked mode ignores system volume broadcasts");
            // Unrelated STREAM_DEVICES_CHANGED_ACTION while unlinked must never drop volume to 1% or block gestures/mute.
            plugin.setUsbExclusiveVolume(unlinkedA.volume, 41);
            await(() -> unlinkedA.volume.value == 41);
            deliverVolumeBroadcast(app, new android.content.Intent("android.media.STREAM_DEVICES_CHANGED_ACTION"));
            lane.submit(() -> {}).get(3, TimeUnit.SECONDS);
            check(unlinkedA.volume.value == 41 && !unlinkedA.volume.muted, "unlinked route broadcast preserves 41%");
            plugin.setUsbExclusiveVolume(unlinkedA.volume, 0);
            await(() -> unlinkedA.volume.value == 0 && unlinkedA.volume.muted && unlinkedA.systemGain == 0f);
            plugin.setUsbExclusiveVolume(unlinkedA.volume, 85);
            await(() -> unlinkedA.volume.value == 85 && !unlinkedA.volume.muted);
            deliverVolumeBroadcast(app, new android.content.Intent("android.media.STREAM_DEVICES_CHANGED_ACTION"));
            pollVolume(c, lane);
            check(unlinkedA.volume.value == 85 && !unlinkedA.volume.muted && manager.streamWrites == writesBeforeUnlinked,
                    "unlinked route broadcast + poll preserves 85% without system writes");
            hot.unplug();

            // Replugging A001 while unlinked restores uncapped 85/100 directly (no 60% cap!).
            var unlinkedReplug = hot.connect(a, 15, false);
            check(unlinkedReplug.volume.value == 85 && unlinkedReplug.volume.max == 100 && !unlinkedReplug.volume.following
                            && manager.streamWrites == writesBeforeUnlinked,
                    "unlinked replug restores uncapped 85% volume independently");
            hot.unplug();

            // Unseen DAC C003 in independent mode starts at 20% without inheriting A001's 85%.
            var unseenC = hot.connect(cDac, 15, false);
            check(unseenC.volume.value == 20 && unseenC.volume.max == 100 && !unseenC.volume.following,
                    "unseen DAC in independent mode starts at 20%");
            var gate = new java.util.concurrent.CountDownLatch(1);
            lane.execute(() -> {
                try { gate.await(3, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            try {
                plugin.setUsbExclusiveVolume(unseenC.volume, 55);
                plugin.clearRememberedDacVolumes();
                check(plugin.rememberedDacVolumeCount() == 0 && !java.nio.file.Files.exists(dir.resolve(
                        com.excent.audioenhancer.usb.UsbDacVolumeStore.FILENAME)), "clear removes cache and disk");
            } finally { gate.countDown(); }
            await(() -> unseenC.volume.value == 55);
            check(store.count() == 0 && plugin.rememberedDacVolumeCount() == 0, "queued pre-clear drag cannot repopulate");
            hot.unplug();

            var cleared = hot.connect(a, 15, false);
            check(cleared.volume.value == 20 && store.count() == 0, "cleared A starts as unseen 20% in independent mode");
            hot.play(cleared);
            INSTANCE.holdDrain = true;
            int before = INSTANCE.drains;
            c.releaseStream(cleared, true);
            await(() -> INSTANCE.drains > before);
            plugin.setUsbExclusiveVolume(cleared.volume, 0);
            await(() -> plugin.rememberedDacVolumeCount() == 1);
            hot.saved("A001", 0, 100);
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

    private static void trackChangeDescriptorGlitchDoesNotRaiseVolume() throws Exception {
        Build.VERSION.SDK_INT = 33;
        var dir = java.nio.file.Files.createTempDirectory("ae-track-glitch-vol");
        try {
            // Pre-populate uncapped 80/100 for both serial-based and serial-less DAC identities in independent mode.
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
                    true, true, 80, 100, false, 100L);
            mem.recordUserCommittedVolume(modelId,
                    com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.CommitSource.EXPLICIT_SLIDER,
                    true, true, 80, 100, false, 200L);
            store.save(mem.snapshot());
            var indepCfg = UsbExclusiveConfig.defaults().withSystemVolumeLink(false);

            // Case A: product name transiently returns null on song 2 while user is at 15/100.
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
                var s1 = cA.openStream(44100, 2, 2, indepCfg);
                check(s1 != null && prepareOnLane(cA, s1) && s1.volume.value == 80, "case A initial uncapped 80/100");
                s1.playing = true;
                cA.setVolume(s1.volume, 15);
                await(() -> s1.volume.value == 15);
                cA.releaseStream(s1, false);
                laneA.submit(() -> {}).get(2, TimeUnit.SECONDS);
                hideProduct[0] = true;
                var s2 = cA.openStream(48000, 2, 2, indepCfg);
                check(s2 != null && s2.volumeState == s1.volumeState && prepareOnLane(cA, s2)
                                && s2.volume.value == 15,
                        "Issue #5A: transient missing product name on song 2 keeps 15/100 instead of jumping to 80/100");
                cA.releaseStream(s2, false);
            } finally { cA.close(); laneA.awaitTermination(5, TimeUnit.SECONDS); }

            // Case B: serial number fails with SecurityException on song 1 (starts unseen 20/100), succeeds on song 2.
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
                var s1 = cB.openStream(44100, 2, 2, indepCfg);
                check(s1 != null && prepareOnLane(cB, s1) && s1.volume.value == 20,
                        "case B denied serial starts at unseen 20/100");
                cB.releaseStream(s1, false);
                laneB.submit(() -> {}).get(2, TimeUnit.SECONDS);
                denySerial[0] = false;
                var s2 = cB.openStream(48000, 2, 2, indepCfg);
                check(s2 != null && s2.volumeState == s1.volumeState && prepareOnLane(cB, s2)
                                && s2.volume.value == 20,
                        "Issue #5B: serial recovering from unreadable to readable on same connection stays at 20/100");
                s2.playing = true;
                cB.setVolume(s2.volume, 35);
                await(() -> s2.volume.value == 35);
                var savedAfterRecover = store.load().get(serialId.storageKey());
                check(savedAfterRecover != null && savedAfterRecover.value() == 35 && savedAfterRecover.max() == 100,
                        "Issue #1R2: recovered serial persists manual 35/100 instead of leaving stale 80/100");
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
                try { cB.openStream(44100, 2, 2, indepCfg); }
                catch (UsbAudioDeviceController.Busy expected) { busyWhileClosing = true; }
                check(busyWhileClosing && cB.closeInProgress(),
                        "pending native close receipt on detach legitimately rejects premature open with Busy");
                INSTANCE.forcedCloseStatus = 2;
                cB.requestCloseReconcile();
                await(() -> !cB.closeInProgress());
                var s3 = cB.openStream(44100, 2, 2, indepCfg);
                check(s3 != null && prepareOnLane(cB, s3) && s3.volume.value == 35,
                        "Issue #1R2: replug after recovered-serial adjustment restores 35/100 instead of 80/100");
                cB.releaseStream(s3, false);
                laneB.submit(() -> {}).get(2, TimeUnit.SECONDS);
            } finally { INSTANCE.forcedCloseStatus = 2; cB.close(); laneB.awaitTermination(5, TimeUnit.SECONDS); }

            // Case U1: two distinct physical attachments sharing VID/PID with null serial & missing descriptors
            // must NEVER share remembered high volume (85/100 -> B starts at unseen 20/100).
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
                var sa = cU1.openStream(44100, 2, 2, indepCfg);
                check(sa != null && prepareOnLane(cU1, sa) && sa.volume.value == 20,
                        "U1: anonymous DAC A starts at unseen 20/100");
                sa.playing = true;
                cU1.setVolume(sa.volume, 85);
                await(() -> sa.volume.value == 85);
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
                var sb = cU1.openStream(44100, 2, 2, indepCfg);
                check(sb != null && prepareOnLane(cU1, sb) && sb.volume.value == 20,
                        "U1: distinct anonymous DAC B starts at 20/100 (never inherits A's 85/100)");
                cU1.releaseStream(sb, false);
                laneU1.submit(() -> {}).get(2, TimeUnit.SECONDS);
            } finally { cU1.close(); laneU1.awaitTermination(5, TimeUnit.SECONDS); }

            // Case C (Review P1-1): serial returns null (fallback modelId=80/100), then serial recovers,
            // user saves 15/100 (and later 0/100 mute), then lease changes on the SAME physical connection
            // (acceptStreams false/true, permission revoke+regrant, nativeDolby toggle) -> MUST read refined serial!
            boolean[] nullSerial = {true};
            var nullSerialDac = new UsbDevice(0x1234, 0x5678, "S-GLITCH", "Glitch DAC") {
                @Override public String getSerialNumber() { return nullSerial[0] ? null : super.getSerialNumber(); }
            };
            store.save(mem.snapshot());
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
                var s1 = cC.openStream(44100, 2, 2, indepCfg);
                check(s1 != null && prepareOnLane(cC, s1) && s1.volume.value == 80,
                        "P1-1: initial null serial restores model 80/100");
                cC.releaseStream(s1, false);
                laneC.submit(() -> {}).get(2, TimeUnit.SECONDS);
                nullSerial[0] = false;
                var s2 = cC.openStream(48000, 2, 2, indepCfg);
                check(s2 != null && s2.volumeState == s1.volumeState && prepareOnLane(cC, s2)
                                && s2.volume.value == 80,
                        "P1-1: same-lease identity refinement never changes live playback volume");
                s2.playing = true;
                cC.setVolume(s2.volume, 15);
                await(() -> s2.volume.value == 15);
                var savedSerial = store.load().get(serialId.storageKey());
                check(savedSerial != null && savedSerial.value() == 15, "P1-1: manual 15/100 saved under serial");
                cC.releaseStream(s2, false);
                laneC.submit(() -> {}).get(2, TimeUnit.SECONDS);

                // New lease via acceptStreams(false/true) on SAME physical device -> MUST restore 15/100, NOT 80/100!
                cC.acceptStreams(false);
                laneC.submit(() -> {}).get(2, TimeUnit.SECONDS);
                cC.acceptStreams(true);
                var s3 = cC.openStream(44100, 2, 2, indepCfg);
                check(s3 != null && s3.volumeState == s1.volumeState && prepareOnLane(cC, s3)
                                && s3.volume.value == 15,
                        "P1-1: new lease on same attachment reads refined serial 15/100 instead of stale model 80/100");
                cC.releaseStream(s3, false);
                laneC.submit(() -> {}).get(2, TimeUnit.SECONDS);

                // New lease via nativeDolby bypass toggle -> still reads refined serial 15/100!
                cC.setNativeDolby(true);
                laneC.submit(() -> {}).get(2, TimeUnit.SECONDS);
                cC.setNativeDolby(false);
                var s4 = cC.openStream(44100, 2, 2, indepCfg);
                check(s4 != null && s4.volumeState == s1.volumeState && prepareOnLane(cC, s4)
                                && s4.volume.value == 15,
                        "P1-1: Dolby bypass lease rotation reads refined serial 15/100");
                // Explicit mute under refined serial persists across permission revoke+regrant!
                s4.playing = true;
                cC.setVolume(s4.volume, 0);
                await(() -> s4.volume.muted);
                appC.usb.authorized = false;
                cC.snapshot();
                await(() -> s4.released.get());
                laneC.submit(() -> {}).get(2, TimeUnit.SECONDS);
                appC.usb.authorized = true;
                var s5 = cC.openStream(44100, 2, 2, indepCfg);
                check(s5 != null && prepareOnLane(cC, s5) && s5.volume.muted && s5.volume.value == 0,
                        "P1-1: permission regrant on same attachment honors refined serial mute 0/100");
                cC.releaseStream(s5, false);
                laneC.submit(() -> {}).get(2, TimeUnit.SECONDS);
            } finally { cC.close(); laneC.awaitTermination(5, TimeUnit.SECONDS); }
        } finally {
            java.nio.file.Files.deleteIfExists(dir.resolve(com.excent.audioenhancer.usb.UsbDacVolumeStore.FILENAME));
            java.nio.file.Files.deleteIfExists(dir.resolve(com.excent.audioenhancer.usb.UsbDacVolumeStore.FILENAME + ".tmp"));
            java.nio.file.Files.deleteIfExists(dir);
        }
    }

    private static void tailAttenuationNextSameLease(int mode) throws Exception {
        Build.VERSION.SDK_INT = 33;
        Application app = new Application();
        var manager = new AudioManager();
        app.routeManager = manager;
        manager.outputs = new AudioDeviceInfo[]{new AudioDeviceInfo(11, 101)};
        manager.level = 6;
        var c = controller(app);
        check(c.startListening(), "tail mute persistence listener");
        c.acceptStreams(true);
        var lane = (ScheduledThreadPoolExecutor) field(c, "lane");
        var cfg = mode == 2 ? UsbExclusiveConfig.defaults() : UsbExclusiveConfig.defaults().withSystemVolumeLink(false);
        int startLevel = mode == 2 ? 6 : 60;
        int scaleMax = mode == 2 ? 15 : 100;
        try {
            var tail = c.openStream(44100, 2, 2, cfg);
            check(tail != null && prepareOnLane(c, tail), "actual prior direct owner");
            tail.playing = true;
            tail.allowWrites();
            c.setVolume(tail.volume, startLevel);
            await(() -> tail.volume.value == startLevel);
            var zeros = java.nio.ByteBuffer.allocateDirect(16384);
            check(tail.write(zeros, zeros.remaining(), false) > 0, "actual synthetic PCM enters tail");
            await(() -> tail.started);
            var oldView = tail.volume;
            int drains = INSTANCE.drains;
            int writes = manager.streamWrites;
            long generation = tail.volumeLease;
            INSTANCE.holdDrain = true;
            int desired = mode == 0 ? 0 : mode == 1 ? 25 : 2;
            try {
                c.releaseStream(tail, true);
                await(() -> INSTANCE.drains > drains);
                check(c.owner() == null && field(c, "connectedOwner") == tail && field(c, "drainingStream") == tail,
                        "actual connected draining owner and no active successor");
                if (mode == 2) {
                    // Upward system broadcast during drain must NEVER amplify retiring tail above 6/15!
                    manager.level = 14;
                    deliverVolumeBroadcast(app, volumeChanged(6, 14));
                    Thread.sleep(30);
                    check(tail.volume.value == 6, "upward broadcast never amplifies retiring draining tail");
                    manager.level = 2;
                    deliverVolumeBroadcast(app, volumeChanged(14, 2));
                } else {
                    c.setVolume(oldView, desired);
                }
                await(() -> tail.volume != null && tail.volume.value == desired);
                check(mode == 0 ? tail.volume.muted && INSTANCE.level == 0f
                        : !tail.volume.muted && INSTANCE.level > 0f
                                && INSTANCE.level <= ((float) desired / scaleMax) * ((float) desired / scaleMax) + 1e-6f,
                        "actual tail gain applied");
                check(c.explicitUsbMuteIntent() == (mode == 0) && manager.streamWrites == writes,
                        "tail reduction does not write system stream or falsely infer explicit mute");
                INSTANCE.confirmTail();
            } finally {
                INSTANCE.holdDrain = false;
            }
            lane.submit(() -> {}).get(2, TimeUnit.SECONDS);
            var next = c.openStream(44100, 2, 2, cfg);
            check(next != null && next.volumeLease == generation && next.volumeState == tail.volumeState,
                    "next actual track on same attachment and direct lease");
            check(prepareOnLane(c, next) && next.volumeVerified && next.volume.value == desired
                            && next.volume.muted == (mode == 0) && next.volume.token != oldView.token
                            && INSTANCE.level <= ((float) desired / scaleMax) * ((float) desired / scaleMax) + 1e-6f,
                    "same lease fresh track retains tail attenuation without double reduction or jump");
            check(manager.streamWrites == writes, "next track does not issue unexpected system write");
            c.releaseStream(next, false);
        } finally {
            INSTANCE.holdDrain = false;
            c.close();
            lane.awaitTermination(5, TimeUnit.SECONDS);
        }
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
        backgroundAbsoluteLinkageAndZeroRecovery();
        hardwareStepPause();
        unknownAndCoarseVolume();
        dacVolumeMemory();
        trackChangeDescriptorGlitchDoesNotRaiseVolume();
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
