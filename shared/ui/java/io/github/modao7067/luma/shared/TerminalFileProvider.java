package io.github.modao7067.luma.shared;

import android.content.*;
import android.database.*;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;
import java.io.*;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class TerminalFileProvider extends ContentProvider {
    private static final ScheduledExecutorService CLEANER=Executors.newSingleThreadScheduledExecutor(r->{
        Thread t=new Thread(r,"LumaTerminalFileCleaner");t.setDaemon(true);return t;
    });
    @Override public boolean onCreate(){return true;}
    static String mime(String name){
        int dot=name.lastIndexOf('.');String extension=dot<0 ? "" : name.substring(dot+1).toLowerCase(Locale.ROOT);
        switch(extension){
            case "apk": return "application/vnd.android.package-archive";
            case "md":
            case "markdown": return "text/markdown";
            case "diff":
            case "patch": return "text/x-diff";
            case "svg": return "image/svg+xml";
            case "pdf": return "application/pdf";
            case "png": return "image/png";
            case "jpg":
            case "jpeg": return "image/jpeg";
            case "webp": return "image/webp";
            case "gif": return "image/gif";
            case "bmp": return "image/bmp";
            case "json": return "application/json";
            case "txt":
            case "log":
            case "csv":
            case "kt":
            case "kts":
            case "java":
            case "py":
            case "js":
            case "ts":
            case "tsx":
            case "jsx":
            case "c":
            case "h":
            case "cpp":
            case "rs":
            case "go":
            case "sh":
            case "yaml":
            case "yml":
            case "toml":
            case "ini":
            case "conf":
            case "sql": return "text/plain";
            default: break;
        }
        String mime=MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
        return mime==null ? "application/octet-stream" : mime;
    }
    private static boolean isValidFileNameSegment(String name){
        if(name==null||name.isEmpty()||".".equals(name)||"..".equals(name))return false;
        return name.indexOf('/')<0&&name.indexOf('\\')<0&&name.indexOf('\0')<0;
    }
    private static boolean isChildOf(File parent,File child){
        try{
            String parentPath=parent.getCanonicalPath();
            String childPath=child.getCanonicalPath();
            String prefix=parentPath.endsWith(File.separator) ? parentPath : parentPath+File.separator;
            return childPath.startsWith(prefix);
        }catch(IOException e){
            return false;
        }
    }
    private static boolean isSameDirectory(File left,File right){
        if(left==null||right==null)return false;
        try{
            return left.getCanonicalPath().equals(right.getCanonicalPath());
        }catch(IOException e){
            return left.equals(right);
        }
    }
    private File baseDirectory(){
        return new File(getContext().getCacheDir(),"terminal-open");
    }
    private File file(Uri uri)throws FileNotFoundException {
        List<String> segments=uri.getPathSegments();
        if(segments==null||segments.size()!=2)throw new FileNotFoundException();
        String token=segments.get(0);
        if(!token.matches("open-[A-Za-z0-9.-]+")||token.contains(".."))throw new FileNotFoundException();
        File base=baseDirectory();
        File entry=new File(base,token);
        if(!isChildOf(base,entry))throw new FileNotFoundException();
        if(entry.isDirectory()){
            String name=segments.get(1);
            if(!isValidFileNameSegment(name))throw new FileNotFoundException();
            File nested=new File(entry,name);
            if(!isChildOf(entry,nested)||!nested.isFile()){
                throw new FileNotFoundException(com.termux.terminal.LumaLang.tr("文件预览已过期，请重新点击链接","File preview expired; tap the link again"));
            }
            return nested;
        }
        if(!entry.isFile())throw new FileNotFoundException(com.termux.terminal.LumaLang.tr("文件预览已过期，请重新点击链接","File preview expired; tap the link again"));
        return entry;
    }
    @Override public String getType(Uri uri){return mime(uri.getLastPathSegment()==null ? "" : uri.getLastPathSegment());}
    @Override public ParcelFileDescriptor openFile(Uri uri,String mode)throws FileNotFoundException {
        if(!mode.equals("r"))throw new FileNotFoundException("Read only");
        File base=baseDirectory();
        File f=file(uri);
        ParcelFileDescriptor pfd=ParcelFileDescriptor.open(f,ParcelFileDescriptor.MODE_READ_ONLY);
        boolean flatTerminalFile=isSameDirectory(f.getParentFile(),base)&&!f.getName().startsWith("open-media-");
        if(flatTerminalFile){
            CLEANER.schedule(()->{
                if(f.isFile()&&System.currentTimeMillis()-f.lastModified()>=55_000L)f.delete();
            },60,TimeUnit.SECONDS);
        }
        return pfd;
    }
    @Override public Cursor query(Uri uri,String[] projection,String selection,String[] args,String sort){
        try{
            File f=file(uri);String[]columns=projection==null ? new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE} : projection;
            MatrixCursor cursor=new MatrixCursor(columns);Object[]values=new Object[columns.length];
            String displayName=uri.getLastPathSegment();
            if(displayName==null||displayName.isEmpty())displayName=f.getName();
            for(int i=0;i<columns.length;i++)if(columns[i].equals(OpenableColumns.DISPLAY_NAME))values[i]=displayName;else if(columns[i].equals(OpenableColumns.SIZE))values[i]=f.length();
            cursor.addRow(values);return cursor;
        }catch(FileNotFoundException e){return null;}
    }
    @Override public Uri insert(Uri u,ContentValues v){throw new UnsupportedOperationException();}
    @Override public int update(Uri u,ContentValues v,String s,String[] a){throw new UnsupportedOperationException();}
    @Override public int delete(Uri u,String s,String[] a){throw new UnsupportedOperationException();}
}
