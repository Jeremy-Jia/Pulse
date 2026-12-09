package dev.pulse.thermal;

import android.content.Context;
import android.os.Process;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;

public final class RootEngine {
    static final String BASE="/data/adb/pulse-thermal", RUNNER=BASE+"/runner.sh";
    private final Context context;
    private ConfigCodec codec;
    ThermalProfile profile;
    volatile boolean rootGranted=false;
    volatile boolean bootResumeAvailable=false;
    private File stage;
    RootEngine(Context c) { context=c.getApplicationContext(); }
    static String q(String s) { return "'"+s.replace("'","'\\''")+"'"; }
    static String root(String command) throws Exception {
        java.lang.Process p=(android.os.Build.DEVICE.equals("hongkong")?new ProcessBuilder("su","-M","-c",command):new ProcessBuilder("su","-c",command)).redirectErrorStream(true).start();
        // Every operation is noninteractive. EOF also prevents a procfs race in
        // a shell pipeline from accidentally waiting for input from the app.
        p.getOutputStream().close();
        ByteArrayOutputStream output=new ByteArrayOutputStream();
        Thread reader=new Thread(() -> {
            try(InputStream in=p.getInputStream()) { byte[] b=new byte[8192]; int n; while((n=in.read(b))!=-1) { if(output.size()<3_000_000) output.write(b,0,n); } } catch(Exception ignored) {}
        },"thermal-root-output");
        reader.setDaemon(true); reader.start();
        if(!p.waitFor(40,TimeUnit.SECONDS)) { p.destroyForcibly(); throw new IllegalStateException("Root 请求超时；请检查 KernelSU 授权"); }
        reader.join(2000);
        String text=new String(output.toByteArray(),StandardCharsets.UTF_8);
        if(p.exitValue()!=0) throw new IllegalStateException(text.trim().isEmpty()?"Root 命令未完成，退出码 "+p.exitValue():friendly(text));
        return text;
    }
    void connect() throws Exception {
        bootResumeAvailable=false;
        if(!root("id -u").trim().equals("0")) throw new IllegalStateException("需要 Root 权限");
        rootGranted=true;
        profile=ThermalProfile.forDevice(root("getprop ro.product.device").trim());
        for(int group:profile.groups) {
            verifyTable(group,"scaling_available_frequencies",profile.normalTable(group));
            if(profile.boostTable(group).length>0) verifyTable(group,"scaling_boost_frequencies",profile.boostTable(group));
        }
        if(!profile.runtimeMount && root("getprop persist.vendor.aes_whitebox.encrypt").trim().equals("true")) throw new IllegalStateException("此固件配置编码未适配");
        stage=new File(context.getFilesDir(),"stage"); if(!stage.isDirectory() && !stage.mkdirs()) throw new IllegalStateException("无法创建本地准备目录");
        File binary=new File(stage,"firmware.bin"), original=new File(stage,"original.bin"), script=new File(stage,"runner.sh");
        int uid=Process.myUid();
        root("cp /vendor/bin/mi_thermald "+q(binary.getPath())+" && cp /odm/etc/thermal-normal.conf "+q(original.getPath())+
            " && chown "+uid+":"+uid+" "+q(binary.getPath())+" "+q(original.getPath())+" && chmod 600 "+q(binary.getPath())+" "+q(original.getPath()));
        File key=new File(stage,"private.key"), copy=new File(stage,"vendor-copy.so");
        byte[] recovered=null;
        try {
            byte[] bytes=Files.readAllBytes(binary.toPath()), ciphertext=Files.readAllBytes(original.toPath());
            if(!ConfigCodec.sha(bytes).equals(profile.binarySha)||!ConfigCodec.sha(ciphertext).equals(profile.cipherSha)) throw new IllegalStateException("此系统温控版本尚未验证，拒绝套用旧配置");
            if(profile.runtimeMount) {
                String helper=new File(context.getApplicationInfo().nativeLibraryDir,"libpulsecodec.so").getPath();
                root(q(helper)+" "+q(binary.getPath())+" "+q(copy.getPath())+" "+q(key.getPath())+" && chown "+uid+":"+uid+" "+q(key.getPath()));
                recovered=Files.readAllBytes(key.toPath());
            }
            codec=new ConfigCodec(profile,bytes,ciphertext,recovered);
        } finally {
            if(recovered!=null) java.util.Arrays.fill(recovered,(byte)0);
            root("rm -f "+q(key.getPath())+" "+q(copy.getPath())+" "+q(binary.getPath()));
        }
        try(InputStream in=context.getAssets().open("thermal/runner.sh")) { Files.write(script.toPath(),readAll(in)); }
        String scriptSha=ConfigCodec.sha(Files.readAllBytes(script.toPath()));
        // Retire the old controller with its own restoration implementation.
        // Preserve only an ongoing unlimited policy, from its actual session
        // files (not possibly edited UI preferences). Timed/thermal-paused
        // sessions end safely rather than acquiring a fresh timer on upgrade.
        String migrationId=Long.toString(System.currentTimeMillis());
        String retireLegacyBoot=profile.runtimeMount ?
            "if [ -s $d/boot.id ] && [ \"$(cat $d/boot.id)\" != \"$(cat /proc/sys/kernel/random/boot_id)\" ] && grep -qx resume_boot=0 $d/policy.env; then "+
            "echo REBOOT_RECOVERY > $d/reason && echo restored > $d/phase.new && mv $d/phase.new $d/phase; exit $?; fi; " : "";
        String migration=root("if [ -f "+BASE+"/current ] && [ -f "+RUNNER+" ] && [ \"$(sha256sum "+RUNNER+" | cut -d ' ' -f 1)\" != "+q(scriptSha)+" ]; then " +
            "id=$(cat "+BASE+"/current); case \"$id\" in ''|*[!0-9]*) exit 1;; esac; d="+BASE+"/sessions/$id; state=$(cat $d/phase); " +
            "case \"$state\" in active|paused|thermal_paused|thermal_pausing|starting|restoring|recovery_failed) " +
            retireLegacyBoot+
            "resume=0; case \"$state\" in active|paused) grep -qx duration=0 $d/policy.env && resume=1;; esac; " +
            // Old runners can block while checking an exiting guard after
            // they have already verified and committed factory restoration.
            "/system/bin/timeout -k 2 20 /system/bin/sh "+RUNNER+" restore \"$id\" CONTROLLER_UPDATE || " +
            "{ [ \"$(cat $d/phase)\" = restored ] && [ \"$(cat $d/reason)\" = CONTROLLER_UPDATE ]; } || exit 1; " +
            "if [ \"$resume\" = 1 ]; then n="+BASE+"/sessions/"+migrationId+"; mkdir $n && cp $d/policy.env $d/original.bin $d/trial.bin $n/ || exit 1; echo MIGRATE; fi;; esac; fi");
        root("mkdir -p "+BASE+"/sessions && chmod 700 "+BASE+" "+BASE+"/sessions; " +
            "if [ -f "+q(BASE+"/current")+" ]; then id=$(cat "+q(BASE+"/current")+"); state=$(cat "+BASE+"/sessions/$id/phase 2>/dev/null); " +
            "case \"$state\" in active|paused|thermal_paused|thermal_pausing|starting|restoring|recovery_failed) [ \"$(sha256sum "+RUNNER+" | cut -d ' ' -f 1)\" = "+q(scriptSha)+" ] || { echo ERROR RESTORE_BEFORE_UPDATE; exit 1; };; esac; fi; " +
            "cp "+q(script.getPath())+" "+RUNNER+".new && chown root:root "+RUNNER+".new && chmod 600 "+RUNNER+".new && /system/bin/sh -n "+RUNNER+".new && mv "+RUNNER+".new "+RUNNER);
        if(migration.contains("MIGRATE")) root("/system/bin/sh "+RUNNER+" start "+migrationId);
        bootResumeAvailable=!profile.runtimeMount || root(
            "[ -x /data/adb/ksud ] && [ -x /data/adb/ksu/bin/busybox ] && [ -x /system/bin/flock ] && "+
            "[ -x /system/bin/nsenter ] && /system/bin/nsenter -t 1 -m -- /system/bin/true && echo READY || true"
        ).trim().equals("READY");
    }
    Snapshot status() throws Exception { return new Snapshot(root("/system/bin/sh "+RUNNER+" reconcile")); }
    void start(Policy p) throws Exception {
        p.validate(); if(codec==null) connect();
        if(!p.profile.device.equals(profile.device)) throw new IllegalStateException("策略设备与连接设备不一致");
        if(p.resume && !bootResumeAvailable) throw new IllegalStateException("当前 Root 环境无法注册开机继续，请先连接支持启动脚本的 KernelSU");
        if(p.gpuEnabled) {
            String[] parts=root("cat /sys/class/kgsl/kgsl-3d0/gpu_available_frequencies").trim().split("\\s+");
            int[] actual=new int[parts.length]; for(int i=0;i<parts.length;i++) actual[i]=Integer.parseInt(parts[i]);
            if(!java.util.Arrays.equals(actual,profile.gpuTable())) throw new IllegalStateException("GPU 频率表已变化，拒绝修改曲线");
        }
        byte[] plain=codec.make(p.mode,p.cap0,p.cap3,p.cap6,p.boostPercent,p.curve0,p.curve3,p.curve6,p.gpuEnabled,p.gpuCapHz), encrypted=codec.encode(plain);
        String id=Long.toString(System.currentTimeMillis());
        File trial=new File(stage,"trial.bin"), policy=new File(stage,"policy.env");
        Files.write(trial.toPath(),encrypted);
        String env="battery_limit="+p.batteryC*10+"\nbody_limit="+p.bodyC*1000+"\ncpu_limit="+(p.cpuGuard?p.cpuC*1000:0)+
            "\nbody_mode="+(p.regulatesBody()?"performance":"stop")+"\nbody_resume="+p.bodyC*1000+
            "\nthermal_auto_resume="+(p.thermalAutoResume?1:0)+"\nbattery_resume="+p.batteryResumeC*10+"\ncpu_resume="+p.cpuResumeC*1000+
            "\nduration="+(p.unlimited?0:p.minutes*60)+"\nresume_boot="+(p.unlimited&&p.resume?1:0)+"\ncap0="+p.cap0+"\ncap3="+p.cap3+"\ncap6="+p.cap6+
            "\ngpu_enabled="+(p.gpuEnabled?1:0)+"\ngpu_cap_hz="+(p.gpuEnabled?p.gpuCapHz:0)+"\ngpu_level="+(p.gpuEnabled?profile.gpuLevel(p.gpuCapHz):0)+
            "\nmode="+p.mode+"\nboost_percent="+p.boostPercent+"\nowner_uid="+Process.myUid()+"\ntrial_hash="+ConfigCodec.sha(plain)+"\ntrial_cipher_hash="+ConfigCodec.sha(encrypted)+"\n";
        Files.write(policy.toPath(),env.getBytes(StandardCharsets.UTF_8));
        String d=BASE+"/sessions/"+id;
        root("mkdir "+d+" && cp "+q(trial.getPath())+" "+d+"/trial.bin && cp "+q(new File(stage,"original.bin").getPath())+" "+d+
            "/original.bin && cp "+q(policy.getPath())+" "+d+"/policy.env && chown -R root:root "+d+" && chmod 700 "+d+
            " && chmod 600 "+d+"/* && /system/bin/sh "+RUNNER+" start "+id);
    }
    void stop() throws Exception {
        root("if grep -q '^  stop)' "+RUNNER+" 2>/dev/null; then /system/bin/sh "+RUNNER+" stop; "+
            "elif [ -f "+BASE+"/current ]; then id=$(cat "+BASE+"/current); /system/bin/sh "+RUNNER+" restore \"$id\" MANUAL; fi");
    }
    /** Update the current session and its hook in the same root operation. */
    boolean updateBootResume(boolean enabled) throws Exception {
        if(profile==null) throw new IllegalStateException("请先连接 Root");
        if(enabled && !bootResumeAvailable) throw new IllegalStateException("当前 Root 环境无法注册开机继续");
        return root("/system/bin/sh "+RUNNER+" set-resume "+(enabled?1:0)).trim().equals("OK UPDATED");
    }
    String export() throws Exception { return root("/system/bin/sh "+RUNNER+" export"); }
    private static byte[] readAll(InputStream input) throws Exception {
        ByteArrayOutputStream out=new ByteArrayOutputStream(); byte[] buffer=new byte[8192]; int n;
        while((n=input.read(buffer))!=-1) out.write(buffer,0,n); return out.toByteArray();
    }
    private static void verifyTable(int policy,String node,int[] expected) throws Exception {
        String[] parts=root("cat /sys/devices/system/cpu/cpufreq/policy"+policy+"/"+node).trim().split("\\s+");
        int[] actual=new int[parts.length]; for(int i=0;i<parts.length;i++) actual[i]=Integer.parseInt(parts[i]);
        java.util.Arrays.sort(actual);
        if(!java.util.Arrays.equals(actual,expected)) throw new IllegalStateException("CPU 频率表已变化，此内核尚未适配温控修改");
    }
    private static String friendly(String text) {
        String code=text.trim();
        if(code.contains("PREFLIGHT_BODY_LIMIT")) return "机身已达到所选停止温度，请冷却后重试";
        if(code.contains("PREFLIGHT_BATTERY_LIMIT")) return "电池已达到所选停止温度，请冷却后重试";
        if(code.contains("PREFLIGHT_CPU_LIMIT")) return "CPU 已达到所选停止温度，请冷却后重试";
        if(code.contains("EXISTING_OVERRIDE")) return "已有其他温控配置，请先恢复后再应用";
        if(code.contains("ACTIVE_PROFILE_MISMATCH") || code.contains("NORMAL_PROFILE_REQUIRED")) return "当前不是已适配的原厂普通温控场景，请先退出其他调优工具";
        if(code.contains("FIRMWARE_CHANGED")) return "系统版本已变化，拒绝套用旧配置";
        if(code.contains("KSU_BOOT_UNAVAILABLE")) return "KernelSU 启动脚本环境不可用";
        if(code.contains("BOOT_RECOVERY_FAILED")) return "保存开机继续失败，请检查 KernelSU 后重试";
        if(code.contains("BOOST_UNAVAILABLE")) return "所选 Boost 档当前不可用；请启用系统 Boost 或选择普通频率档";
        if(code.contains("RESTORE_BEFORE_UPDATE")) return "请先恢复原厂策略，再更新控制程序";
        if(code.contains("SESSION_ALREADY_ACTIVE")) return "已有策略运行，请先恢复原厂再修改";
        if(code.contains("Permission denied") || code.contains("denied")) return "Root 被拒绝；请在 KernelSU 授权 Pulse";
        return code.length()>300?code.substring(0,300):code;
    }
}
