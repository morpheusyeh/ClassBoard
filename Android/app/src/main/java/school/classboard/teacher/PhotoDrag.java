package school.classboard.teacher;
import android.annotation.SuppressLint;
import android.graphics.drawable.Drawable;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.widget.ImageView;
import java.util.concurrent.Executor;
final class PhotoDrag {
    interface Report { void error(String message); }
    private float downX,downY,lastX,lastY;
    private boolean moved;
    private int dx,dy;
    private boolean sending;
    private final int touchSlop;
    private final BoardSession.Connection conn;private final Executor worker;
    private final ImageView view;private final Report report;
    @SuppressLint("ClickableViewAccessibility")
    PhotoDrag(ImageView v,BoardSession.Connection connection,Executor executor,Report errors){
        view=v;conn=connection;worker=executor;report=errors;
        touchSlop=ViewConfiguration.get(v.getContext()).getScaledTouchSlop();
        v.setOnTouchListener((unused,e)->touch(e));
    }
    boolean touch(MotionEvent e){
        int action=e.getActionMasked();Drawable d=view.getDrawable();
        if(d==null)return false;
        if(action==MotionEvent.ACTION_DOWN){
            downX=lastX=e.getX();downY=lastY=e.getY();moved=false;
            if(view.getParent()!=null)view.getParent().requestDisallowInterceptTouchEvent(true);
            return true;
        }
        if(action==MotionEvent.ACTION_MOVE||action==MotionEvent.ACTION_UP){
            if(!moved&&Math.hypot(e.getX()-downX,e.getY()-downY)>touchSlop)moved=true;
            double scale=Math.min((double)view.getWidth()/Math.max(1,d.getIntrinsicWidth()),(double)view.getHeight()/Math.max(1,d.getIntrinsicHeight()));
            dx+=(int)Math.round((e.getX()-lastX)*10000/Math.max(1,d.getIntrinsicWidth()*scale));
            dy+=(int)Math.round((e.getY()-lastY)*10000/Math.max(1,d.getIntrinsicHeight()*scale));
            lastX=e.getX();lastY=e.getY();flush();
        }
        if(action==MotionEvent.ACTION_UP){
            if(view.getParent()!=null)view.getParent().requestDisallowInterceptTouchEvent(false);
            // 仅在未发生拖动时补齐无障碍点击回调，避免拖动图片结束误触点击。
            if(!moved)view.performClick();
        }else if(action==MotionEvent.ACTION_CANCEL){
            if(view.getParent()!=null)view.getParent().requestDisallowInterceptTouchEvent(false);
        }
        return true;
    }
    private void flush(){
        if(sending||(dx==0&&dy==0))return;
        if(!view.isShown()||!view.hasWindowFocus()){dx=dy=0;return;}
        int x=Math.max(-10000,Math.min(10000,dx)),y=Math.max(-10000,Math.min(10000,dy));dx=dy=0;sending=true;
        worker.execute(()->{try{BoardApi.deliver(conn,"scene",new byte[]{80,(byte)x,(byte)(x>>8),(byte)y,(byte)(y>>8)});}
            catch(Exception e){view.post(()->{dx=dy=0;report.error(e.getMessage());});}
            finally{view.post(()->{sending=false;flush();});}});
    }
}
