package dev.pulse.thermal;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public final class Snapshot {
    private final Map<String,String> values = new HashMap<>();
    public Snapshot(String raw) { for (String line: raw.split("\n")) { int n=line.indexOf('='); if(n>0) values.put(line.substring(0,n), line.substring(n+1).trim()); } }
    public String s(String k) { return values.getOrDefault(k, ""); }
    public long n(String k) { try { return Long.parseLong(s(k)); } catch(Exception ignored) { return 0; } }
    /** Session ownership includes a paused scene; it is not a stopped session. */
    public boolean active() { return s("state").equals("active") || s("state").equals("starting") || paused() || thermalPaused() || s("state").equals("thermal_pausing"); }
    public boolean inactive() { return s("state").equals("idle") || s("state").equals("restored"); }
    public boolean thermalPaused() { return s("state").equals("thermal_paused"); }
    public String resumeRule() { return (n("cpu_limit")>0?"CPU ≤"+n("cpu_resume")/1000+"°C · ":"")+"电池 ≤"+n("battery_resume")/10+"°C · 机身 <"+n("body_limit")/1000+"°C，稳定 5 秒后恢复"; }
    public boolean paused() { return s("state").equals("paused"); }
    public boolean globalControl() { return s("global_control").equals("1"); }
    public boolean firmwareScene() { return globalControl() && s("control_profile").equals("firmware_scene"); }
    public boolean bootPending() { return s("state").equals("boot_pending"); }
    public boolean bootResumed() { return s("state").equals("active") && !s("boot_parent").isEmpty(); }
    public boolean regulatesBody() { return s("body_mode").equals("regulate") || s("body_mode").equals("performance"); }
    public String bodyRule() {
        return s("body_mode").equals("performance")?"机身 ≥"+n("body_limit")/1000+"°C 降频 / 低于上限撤销降温限频":
            "机身 "+n("body_limit")/1000+"°C 降频 / "+n("body_resume")/1000+"°C 回升";
    }
    public boolean cooling() { return s("state").equals("active") && regulatesBody() && n("cooling_level")>0; }
    public boolean recoveryFailed() { return s("state").equals("recovery_failed"); }
    public boolean unprotected() { return s("state").equals("unprotected"); }
    public boolean restoring() { return s("state").equals("restoring"); }
    public String temperature(String key, int divisor) { return n(key)>0 ? String.format(Locale.ROOT,"%.1f°", n(key)/(double)divisor) : "—"; }
    public String frequency(String key) { return n(key)>0 ? String.format(Locale.ROOT,"%.2f",n(key)/1000000d) : "—"; }
    public String countdown() {
        if (unprotected()) return "守护异常";
        if (restoring()) return "恢复中";
        if (bootPending()) return "等待开机恢复";
        if (!active()) return "未运行";
        if (thermalPaused()) return "等待降温 · 自动恢复";
        if (paused()) return "等待场景恢复";
        if (n("remaining")<0) return s("resume").equals("1") ? "持续 · 开机继续" : "持续运行";
        long seconds=Math.max(0,n("remaining"));
        return String.format(Locale.ROOT,"%02d:%02d",seconds/60,seconds%60);
    }
    public String reason() {
        if(recoveryFailed()) return "恢复未确认，请点击恢复原厂重试";
        if(restoring()) return "正在恢复原厂配置，尚未确认完成";
        if(thermalPaused()) return s("reason").equals("CPU_LIMIT")?"CPU 热点触发保护，已暂停性能策略":"电池温度触发保护，已暂停性能策略";
        return switch(s("reason")) {
            case "MANUAL" -> "手动恢复原厂";
            case "TIMER", "DEADLINE_FALLBACK" -> "倒计时结束，已恢复原厂";
            case "BATTERY_LIMIT" -> "电池达到停止温度，已恢复原厂";
            case "BODY_LIMIT" -> "估算机身达到停止温度，已恢复原厂";
            case "CPU_LIMIT" -> "CPU 达到停止温度，已恢复原厂";
            case "REBOOT_RECOVERY" -> "重启后恢复原厂";
            case "BOOT_PENDING" -> "等待 KernelSU 在开机完成后校验并恢复策略";
            case "BOOT_HOOK_MISSED" -> "开机继续未执行，当前使用系统默认策略";
            case "BOOT_RECHECK_FAILED" -> "开机校验未通过，未应用保存的策略";
            case "FIRMWARE_CHANGED" -> "系统已更新，已退出旧版本温控策略";
            case "SCENE_CHANGED" -> "系统切换温控场景，已恢复原厂";
            case "SCENE_PAUSED" -> "场景暂不兼容，已暂停；回到普通场景后继续";
            case "CONFIG_CHANGED" -> "检测到其他策略变化，已恢复原厂";
            case "GUARD_UNHEALTHY" -> unprotected()?"守护身份或心跳异常，配置可能仍生效":"守护状态异常，已恢复原厂";
            case "CONTROLLER_UPDATE" -> "控制程序升级，旧策略已恢复原厂";
            case "WATCHDOG_LOST", "SENTRY_LOST", "WATCHDOG_EXIT", "ACTIVATION_TIMEOUT", "ACTIVATION_FAILED" -> "守护退出，已恢复原厂";
            case "APP_REMOVED" -> "应用卸载，已恢复原厂";
            case "THERMAL_SERVICE_STOPPED" -> "系统温控服务异常，已停止";
            case "CONTROL_ERROR" -> "温度调频执行异常，已恢复原厂";
            case "SENSOR_ERROR" -> "温度读取异常，已停止";
            case "RECOVERY_FAILED" -> "恢复未确认，请点击恢复原厂重试";
            default -> "尚无运行记录";
        };
    }
}
