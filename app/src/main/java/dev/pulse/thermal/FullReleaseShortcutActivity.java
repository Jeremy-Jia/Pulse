package dev.pulse.thermal;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;

/** Permission-protected activity for system key actions. */
public final class FullReleaseShortcutActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state == null) {
            KeyguardManager keyguard = getSystemService(KeyguardManager.class);
            if (keyguard == null || keyguard.isKeyguardLocked()) {
                Toast.makeText(this,"请先解锁，再启动 Pulse 全频释放",Toast.LENGTH_SHORT).show();
            } else {
                Intent launch = new Intent(this, MainActivity.class)
                    .setAction(ThermalService.START_FULL_RELEASE)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP |
                        Intent.FLAG_ACTIVITY_SINGLE_TOP);
                startActivity(launch);
            }
        }
        finishAndRemoveTask();
    }
}
