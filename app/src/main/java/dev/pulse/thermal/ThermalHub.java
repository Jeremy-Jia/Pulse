package dev.pulse.thermal;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

final class ThermalHub {
    interface Listener { void update(); }
    private static ThermalHub instance;
    static synchronized ThermalHub get(Context c) { if(instance==null) instance=new ThermalHub(c); return instance; }
    final CopyOnWriteArrayList<Listener> listeners=new CopyOnWriteArrayList<>();
    final Handler main=new Handler(Looper.getMainLooper());
    final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor();
    final RootEngine engine;
    volatile Snapshot snapshot=new Snapshot("");
    volatile boolean connected=false, busy=false, statusKnown=false;
    volatile String message="连接 Root，核对设备适配";
    private ThermalHub(Context c) {
        engine=new RootEngine(c);
        worker.scheduleWithFixedDelay(() -> { if(connected && !listeners.isEmpty()) refresh(); },1,2,TimeUnit.SECONDS);
    }
    void emit() { main.post(() -> { for(Listener l:listeners) l.update(); }); }
    void connect() {
        if(busy) return; busy=true; message="正在请求 Root 并验证固件…"; emit();
        worker.execute(() -> { try { engine.connect(); connected=true; snapshot=engine.status(); statusKnown=true; message=engine.profile.name+" · 当前固件适配通过"; }
            catch(Exception e) { connected=false; statusKnown=false; message=e.getMessage(); Log.w("PulseThermal","connect failed",e); } finally { busy=false; emit(); } });
    }
    void apply(Policy p) { apply(p,false); }
    void apply(Policy p,boolean fromShortcut) {
        if(busy) return; busy=true; message="正在应用策略并校验实际加载结果…"; emit();
        worker.execute(() -> { try {
                if(!connected) { engine.connect(); connected=true; }
                if(fromShortcut) {
                    snapshot=engine.status();
                    statusKnown=true;
                    if(snapshot.active() || snapshot.bootPending() || snapshot.restoring() ||
                        snapshot.unprotected() || snapshot.recoveryFailed()) {
                        message=snapshot.s("state").equals("active") && snapshot.s("mode").equals("fullmax")
                            ? "全频释放已经运行中"
                            : "请先停止或恢复当前温控策略，再启动全频释放";
                        return;
                    }
                }
                engine.start(p); snapshot=engine.status(); statusKnown=true; message="策略已生效，独立守护正在运行";
            }
            catch(Exception e) { message=e.getMessage(); android.util.Log.e("PulseThermal","apply failed",e); try { snapshot=engine.status(); statusKnown=true; } catch(Exception ignored) { statusKnown=false; } }
            finally { busy=false; emit(); } });
    }
    void stop() {
        if(busy) return; busy=true; emit();
        worker.execute(() -> { try { android.util.Log.i("PulseThermal","restore begin"); engine.stop(); if(!connected) { engine.connect(); connected=true; } snapshot=engine.status(); statusKnown=true; message="已恢复原厂温控"; android.util.Log.i("PulseThermal","restore complete "+snapshot.s("state")); }
            catch(Exception e) { statusKnown=false; message=e.getMessage(); android.util.Log.e("PulseThermal","restore failed",e); } finally { busy=false; emit(); } });
    }
    void toggleFullRelease(Policy policy, BiConsumer<String, Boolean> finished) {
        if (busy) {
            finished.accept("温控操作进行中，请稍候", false);
            return;
        }
        busy = true;
        message = "正在切换全频释放…";
        emit();
        worker.execute(() -> {
            boolean started = false;
            try {
                if (!connected) {
                    engine.connect();
                    connected = true;
                }
                snapshot = engine.status();
                statusKnown = true;
                if (snapshot.inactive()) {
                    policy.mode = "fullmax";
                    engine.start(policy);
                    snapshot = engine.status();
                    if (!"fullmax".equals(snapshot.s("mode")) || !snapshot.active()) {
                        throw new IllegalStateException(snapshot.reason());
                    }
                    started = true;
                    message = snapshot.thermalPaused() ? "全频释放已开启 · 等待降温" :
                        snapshot.paused() ? "全频释放已开启 · 等待场景恢复" : "全频释放已开启";
                    Log.i("PulseThermal", "Side key enabled full release");
                } else if ("fullmax".equals(snapshot.s("mode"))) {
                    engine.stop();
                    snapshot = engine.status();
                    if (!snapshot.inactive()) throw new IllegalStateException("原厂温控恢复未确认");
                    message = "全频释放已关闭";
                    Log.i("PulseThermal", "Side key disabled full release");
                } else {
                    message = "请先停止当前温控策略";
                }
            } catch (Exception failure) {
                Log.w("PulseThermal", "Side key full release toggle failed", failure);
                String detail = failure.getMessage();
                message = detail == null || detail.isBlank() || detail.length() > 28 ?
                    "全频释放切换失败" : "切换失败 · " + detail;
                try {
                    snapshot = engine.status();
                    statusKnown = true;
                } catch (Exception unavailable) {
                    statusKnown = false;
                }
            } finally {
                String feedback = message;
                boolean enabled = started;
                busy = false;
                main.post(() -> finished.accept(feedback, enabled));
                emit();
            }
        });
    }
    void sync() { statusKnown=false; if(!connected) { connect(); return; } worker.execute(this::refresh); }
    void updateBootResume(boolean enabled) {
        worker.execute(() -> { try { boolean updated=engine.updateBootResume(enabled);
                snapshot=engine.status(); statusKnown=true;
                message=updated?(enabled?"开机继续已写入当前会话":"已关闭开机继续"):"开机继续已保存；应用策略后生效"; }
            catch(Exception e) { message=e.getMessage(); android.util.Log.e("PulseThermal","boot resume update failed",e); }
            finally { emit(); } });
    }
    private void refresh() {
        try { boolean wasActive=snapshot.active(); snapshot=engine.status(); statusKnown=true; if(wasActive && !snapshot.active()) message=snapshot.reason(); } catch(Exception e) { statusKnown=false; message="读取状态失败："+e.getMessage(); }
        emit();
    }
}
