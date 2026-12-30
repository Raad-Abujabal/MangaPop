package com.raad.mangapop.fixture;

import android.app.Activity;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.widget.*;
import java.io.File;

// Standalone local reader. No permissions, network, SDKs or bundled user content.
public final class Reader extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        final File dir = getExternalFilesDir(null);
        final int count = Math.max(1, Math.min(32, getIntent().getIntExtra("pages", 11)));
        final boolean sparse = getIntent().getBooleanExtra("sparse", false);
        final LinearLayout book = new LinearLayout(this);
        book.setOrientation(LinearLayout.VERTICAL);
        final ScrollView pages = new ScrollView(this) {
            float start;
            int current;
            @Override public boolean onInterceptTouchEvent(MotionEvent e) { return true; }
            @Override public void sendAccessibilityEventUnchecked(android.view.accessibility.AccessibilityEvent e) {
                if (!sparse || e.getEventType() != 4096) super.sendAccessibilityEventUnchecked(e);
            }
            @Override public boolean onTouchEvent(MotionEvent e) {
                int h = getHeight();
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    start = e.getY();
                    current = Math.round((float)getScrollY()/h);
                } else if (e.getActionMasked() == MotionEvent.ACTION_MOVE) {
                    scrollTo(0, current*h + Math.round(start-e.getY()));
                } else if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                    int delta = Math.abs(start-e.getY()) < 30 ?
                        (e.getX() < getWidth()/2 ? -1 : 1) : (start>e.getY() ? 1 : -1);
                    int next = (current + count + delta) % count;
                    Log.i("MPGesture","up page="+next+" age="+(SystemClock.uptimeMillis()-e.getEventTime()));
                    scrollTo(0,next*h);
                    postOnAnimation(() -> Log.i("MPGesture","stable page="+next));
                }
                return true;
            }
        };
        pages.setVerticalScrollBarEnabled(false);
        pages.setOverScrollMode(View.OVER_SCROLL_NEVER);
        pages.addView(book);
        setContentView(pages);
        pages.post(() -> {
            for(int i=0;i<count;i++){
                ImageView page=new ImageView(this);
                page.setScaleType(ImageView.ScaleType.FIT_CENTER);
                page.setBackgroundColor(0xfff5f5f5);
                page.setImageBitmap(BitmapFactory.decodeFile(new File(dir,i+".png").getPath()));
                book.addView(page, pages.getWidth(),pages.getHeight());
            }
            pages.scrollTo(0,0);
        });
    }
}
