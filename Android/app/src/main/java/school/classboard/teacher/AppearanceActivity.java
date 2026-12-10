package school.classboard.teacher;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Bundle;

public class AppearanceActivity extends Activity {
    @Override protected void attachBaseContext(Context base){
        SharedPreferences p=base.getSharedPreferences("teacher",MODE_PRIVATE);
        Configuration config=new Configuration(base.getResources().getConfiguration());
        int theme=p.getInt("appearanceTheme",0);
        if(theme!=0)config.uiMode=(config.uiMode & ~Configuration.UI_MODE_NIGHT_MASK)
            | (theme==2 ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO);
        config.fontScale*=1f+0.15f*p.getInt("appearanceFont",0);
        super.attachBaseContext(base.createConfigurationContext(config));
    }
    boolean night(){
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)==Configuration.UI_MODE_NIGHT_YES;
    }
    @Override protected void onCreate(Bundle state){
        setTheme(night()?android.R.style.Theme_Material_NoActionBar:android.R.style.Theme_Material_Light_NoActionBar);
        super.onCreate(state);
    }
}
