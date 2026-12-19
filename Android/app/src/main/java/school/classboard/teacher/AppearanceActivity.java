package school.classboard.teacher;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Bundle;
import java.util.Locale;

public class AppearanceActivity extends Activity {
    protected BoardAppearance ui;
    // 录音与首次下载后的自动听写只在发起页面本次前台期间有效。
    int dictationEpoch;
    Runnable cancelDictation;

    @Override protected void onPause() {
        dictationEpoch++;
        if (cancelDictation != null) cancelDictation.run();
        super.onPause();
    }

    // Lint 31.7.3 未识别 Groovy 配置。构建时校验禁用语言拆分，已核对 AAB 的 LANGUAGE negate。
    @android.annotation.SuppressLint("AppBundleLocaleChanges")
    @Override protected void attachBaseContext(Context base){
        SharedPreferences p=base.getSharedPreferences("teacher",MODE_PRIVATE);
        Configuration config=new Configuration(base.getResources().getConfiguration());
        int theme=p.getInt("appearanceTheme",0);
        if(theme!=0)config.uiMode=(config.uiMode & ~Configuration.UI_MODE_NIGHT_MASK)
            | (theme==2 ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO);
        int fontLevel=Math.max(0,Math.min(2,p.getInt("appearanceFont",0)));
        config.fontScale*=1f+0.15f*fontLevel;
        String lang=p.getString(BoardSession.KEY_LANGUAGE,"system");
        if("en".equals(lang))config.setLocale(Locale.ENGLISH);
        else if("zh-Hans".equals(lang))config.setLocale(Locale.SIMPLIFIED_CHINESE);
        super.attachBaseContext(base.createConfigurationContext(config));
    }
    boolean night(){
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)==Configuration.UI_MODE_NIGHT_YES;
    }
    String tr(String zh){
        return BoardSession.tr(this,zh);
    }
    @Override protected void onCreate(Bundle state){
        IntegrityGuard.enforce(this);
        setTheme(night()?android.R.style.Theme_Material_NoActionBar:android.R.style.Theme_Material_Light_NoActionBar);
        super.onCreate(state);
        ui=BoardAppearance.of(this,night());
    }
    @Override public void startActivity(Intent intent, Bundle options){
        super.startActivity(intent, options);
        if(intent!=null && intent.getComponent()!=null && getPackageName().equals(intent.getComponent().getPackageName())){
            BoardAppearance.applyActivityEnterTransition(this);
        }
    }
    @Override public void startActivityForResult(Intent intent, int requestCode, Bundle options){
        super.startActivityForResult(intent, requestCode, options);
        if(intent!=null && intent.getComponent()!=null && getPackageName().equals(intent.getComponent().getPackageName())){
            BoardAppearance.applyActivityEnterTransition(this);
        }
    }
    @Override public void finish(){
        super.finish();
        if(!(this instanceof MainActivity)){
            BoardAppearance.applyActivityExitTransition(this);
        }
    }
}
