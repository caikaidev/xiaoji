package com.fuji.xiaoji.websocket;

import android.app.Activity;
import android.os.Bundle;
import android.os.Process;
import android.widget.TextView;

/** 独立运行在测试 APK 的进程中，按返回键时保留同一个页面和任务。 */
public class RetainedLaunchTargetActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView page = new TextView(this);
        page.setText("外部测试页 " + Process.myPid() + "/" + getTaskId() + "/" + System.identityHashCode(this));
        setContentView(page);
    }

    @Override
    public void onBackPressed() {
        moveTaskToBack(true);
    }
}
