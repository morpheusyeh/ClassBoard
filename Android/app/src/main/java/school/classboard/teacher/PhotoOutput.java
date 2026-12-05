package school.classboard.teacher;
import android.content.*;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.*;
public final class PhotoOutput extends ContentProvider {
    public boolean onCreate(){return true;}
    private File file(Uri u){if(!"/photo".equals(u.getPath()))throw new IllegalArgumentException();return new File(getContext().getCacheDir(),"classboard-capture.jpg");}
    public String getType(Uri u){file(u);return "image/jpeg";}
    public ParcelFileDescriptor openFile(Uri u,String mode)throws FileNotFoundException{return ParcelFileDescriptor.open(file(u),ParcelFileDescriptor.parseMode(mode));}
    public Cursor query(Uri u,String[] cols,String s,String[] args,String order){File f=file(u);if(cols==null)cols=new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE};
        MatrixCursor c=new MatrixCursor(cols);Object[] a=new Object[cols.length];for(int i=0;i<a.length;i++){if(OpenableColumns.DISPLAY_NAME.equals(cols[i]))a[i]=f.getName();if(OpenableColumns.SIZE.equals(cols[i]))a[i]=f.length();}c.addRow(a);return c;}
    public Uri insert(Uri u,ContentValues v){throw new UnsupportedOperationException();}
    public int update(Uri u,ContentValues v,String s,String[] a){throw new UnsupportedOperationException();}
    public int delete(Uri u,String s,String[] a){throw new UnsupportedOperationException();}
}
