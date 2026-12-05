package school.classboard.teacher;
import android.graphics.drawable.Drawable;
import android.view.MotionEvent;
import android.widget.ImageView;
import java.util.concurrent.Executor;
final class PhotoDrag {
    interface Report { void error(String message); }
    private float lastX,lastY;
    private int dx,dy;
    private boolean sending;
    private final BoardApi api;private final String room;private final Executor worker;
    private final ImageView view;private final Report report;
    PhotoDrag(ImageView v,BoardApi client,String id,Executor executor,Report errors){
        view=v;api=client;room=id;worker=executor;report=errors;
        v.setOnTouchListener((unused,e)->touch(e));
    }
    private boolean touch(MotionEvent e){
        int action=e.getActionMasked();Drawable d=view.getDrawable();
        if(d==null)return false;
        if(action==MotionEvent.ACTION_DOWN){
            lastX=e.getX();lastY=e.getY();view.getParent().requestDisallowInterceptTouchEvent(true);return true;
        }
        if(action==MotionEvent.ACTION_MOVE||action==MotionEvent.ACTION_UP){
            double scale=Math.min((double)view.getWidth()/d.getIntrinsicWidth(),(double)view.getHeight()/d.getIntrinsicHeight());
            dx+=(int)Math.round((e.getX()-lastX)*10000/Math.max(1,d.getIntrinsicWidth()*scale));
            dy+=(int)Math.round((e.getY()-lastY)*10000/Math.max(1,d.getIntrinsicHeight()*scale));
            lastX=e.getX();lastY=e.getY();flush();
        }
        if(action==MotionEvent.ACTION_CANCEL||action==MotionEvent.ACTION_UP)view.getParent().requestDisallowInterceptTouchEvent(false);
        return true;
    }
    private void flush(){
        if(sending||(dx==0&&dy==0))return;
        if(!view.isShown()||!view.hasWindowFocus()){dx=dy=0;return;}
        int x=Math.max(-10000,Math.min(10000,dx)),y=Math.max(-10000,Math.min(10000,dy));dx=dy=0;sending=true;
        worker.execute(()->{try{api.send(room,"scene",new byte[]{80,(byte)x,(byte)(x>>8),(byte)y,(byte)(y>>8)});}
            catch(Exception e){view.post(()->{dx=dy=0;report.error(e.getMessage());});}
            finally{view.post(()->{sending=false;flush();});}});
    }
}
