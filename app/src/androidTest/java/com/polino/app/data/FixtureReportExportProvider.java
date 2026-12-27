package com.polino.app.data;

import android.database.Cursor;
import android.util.Log;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

/** Test APK-only, actual CreateDocument endpoint. No user storage, no raw logs. */
public final class FixtureReportExportProvider extends DocumentsProvider {
    private static final String ROOT = "export-root";
    private static final String TITLE = "Polino Export Fixtures";
    private static final String[] IDS = {"csv","xlsx","pdf"};
    private static final String[] MIME = {"text/csv","application/vnd.openxmlformats-officedocument.spreadsheetml.sheet","application/pdf"};
    private static final String[] NAMES = {"polino-transactions.csv","polino-transactions.xlsx","polino-report.pdf"};
    private static final String[] ROOT_COLS = {Root.COLUMN_ROOT_ID,Root.COLUMN_DOCUMENT_ID,Root.COLUMN_TITLE,Root.COLUMN_FLAGS,
        Root.COLUMN_MIME_TYPES,Root.COLUMN_SUMMARY,Root.COLUMN_ICON,Root.COLUMN_AVAILABLE_BYTES};
    private static final String[] DOC_COLS = {Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,Document.COLUMN_MIME_TYPE,
        Document.COLUMN_FLAGS,Document.COLUMN_SIZE,Document.COLUMN_LAST_MODIFIED,Document.COLUMN_ICON,Document.COLUMN_SUMMARY};
    @Override public boolean onCreate(){return true;}
    private int index(String id) throws FileNotFoundException {
        for(int i=0;i<IDS.length;i++) if(IDS[i].equals(id)) return i;
        throw new FileNotFoundException("Unknown test document");
    }
    private File file(String id) throws FileNotFoundException {
        index(id);
        return new File(getContext().getFilesDir(),"stage135b-" + id);
    }
    @Override public Cursor queryRoots(String[] projection) {
        MatrixCursor c=new MatrixCursor(projection==null ? ROOT_COLS : projection);
        MatrixCursor.RowBuilder r=c.newRow();
        r.add(Root.COLUMN_ROOT_ID,ROOT); r.add(Root.COLUMN_DOCUMENT_ID,ROOT); r.add(Root.COLUMN_TITLE,TITLE);
        r.add(Root.COLUMN_FLAGS,Root.FLAG_LOCAL_ONLY | Root.FLAG_SUPPORTS_CREATE);
        r.add(Root.COLUMN_MIME_TYPES,String.join("\n",MIME)); r.add(Root.COLUMN_SUMMARY,"Synthetic private exports");
        r.add(Root.COLUMN_ICON,android.R.drawable.ic_menu_save); r.add(Root.COLUMN_AVAILABLE_BYTES,1073741824L);
        return c;
    }
    private void doc(MatrixCursor c,String id) throws FileNotFoundException {
        boolean root=ROOT.equals(id); int i=root ? -1 : index(id); File f=root ? null : file(id);
        if(!root && !f.isFile()) throw new FileNotFoundException("Missing synthetic document");
        MatrixCursor.RowBuilder r=c.newRow();
        r.add(Document.COLUMN_DOCUMENT_ID,id); r.add(Document.COLUMN_DISPLAY_NAME,root ? TITLE : NAMES[i]);
        r.add(Document.COLUMN_MIME_TYPE,root ? Document.MIME_TYPE_DIR : MIME[i]);
        r.add(Document.COLUMN_FLAGS,root ? Document.FLAG_DIR_SUPPORTS_CREATE : Document.FLAG_SUPPORTS_WRITE);
        r.add(Document.COLUMN_SIZE,root ? 0L : f.length()); r.add(Document.COLUMN_LAST_MODIFIED,root ? 0L : f.lastModified());
        r.add(Document.COLUMN_ICON,0); r.add(Document.COLUMN_SUMMARY,null);
    }
    @Override public Cursor queryDocument(String id,String[] projection) throws FileNotFoundException {
        MatrixCursor c=new MatrixCursor(projection==null ? DOC_COLS : projection); doc(c,id); return c;
    }
    @Override public Cursor queryChildDocuments(String parent,String[] projection,String sort) throws FileNotFoundException {
        if(!ROOT.equals(parent)) throw new FileNotFoundException("Unknown synthetic root");
        MatrixCursor c=new MatrixCursor(projection==null ? DOC_COLS : projection);
        for(String id:IDS) if(file(id).isFile()) doc(c,id);
        return c;
    }
    @Override public boolean isChildDocument(String parent,String child) {
        if(!ROOT.equals(parent)) return false;
        try {return file(child).isFile();} catch(FileNotFoundException e){return false;}
    }
    @Override public String createDocument(String parent,String mime,String name) throws FileNotFoundException {
        if(!ROOT.equals(parent)) throw new FileNotFoundException("Unknown synthetic root");
        for(int i=0;i<MIME.length;i++) if(MIME[i].equals(mime) && (NAMES[i].equals(name) || NAMES[i].substring(0,NAMES[i].lastIndexOf('.')).equals(name))) {
            try {
                if(!file(IDS[i]).createNewFile()) throw new FileNotFoundException("Already exists");
                Log.d("PolinoExportFixture","created synthetic " + IDS[i]);
                return IDS[i];
            } catch(IOException e) { throw new FileNotFoundException("Synthetic create unavailable"); }
        }
        throw new FileNotFoundException("Unrecognized synthetic file type or name");
    }
    @Override public ParcelFileDescriptor openDocument(String id,String mode,CancellationSignal signal) throws FileNotFoundException {
        File f=file(id); if(!f.isFile()) throw new FileNotFoundException("Missing synthetic document");
        if(!mode.equals("w") && !mode.equals("wt") && !mode.equals("r")) throw new FileNotFoundException("Unsupported synthetic mode");
        int flags=mode.equals("r") ? ParcelFileDescriptor.MODE_READ_ONLY :
            ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_TRUNCATE;
        Log.d("PolinoExportFixture","opened synthetic " + id + " mode=" + mode);
        return ParcelFileDescriptor.open(f,flags);
    }
}
