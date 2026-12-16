package io.github.modao7067.luma.shared;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.*;
import android.graphics.Bitmap;
import android.net.Uri;
import android.provider.Settings;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.Toast;
import com.termux.view.*;
import com.termux.terminal.TerminalFileTypes;
import com.termux.terminal.TerminalLinks;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;

final class TerminalLinkOpener implements AutoCloseable {
    static final int INSTALL_PERMISSION_REQUEST=7342;
    interface Reader {void copy(String path,int pid,File destination,long limit,boolean highlight,int columns)throws IOException;}
    static final long RECENT_FILE_WINDOW_MS = 5L * 60L * 1000L;
    static final long CACHE_BUDGET_BYTES = 128L * 1024L * 1024L;
    private final Activity activity;
    private final Reader reader;
    private final ThreadPoolExecutor worker=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(1),
            r->{Thread t=new Thread(r,"LumaFilePreview");t.setDaemon(true);return t;},new ThreadPoolExecutor.DiscardOldestPolicy());
    private TerminalPreviewView active;
    private TerminalView owner;
    private AlertDialog confirmationDialog;
    private Future<?> pending;
    private volatile TerminalFileTransfer.Cancellation activeTransfer;
    private volatile File pdf,pendingInstall;
    private String pendingInstallName;
    private int generation,fontSize,page,pageCount,pageGeneration,requestedPage;
    private int[] palette;
    private boolean closed,pageBusy;
    TerminalLinkOpener(Activity activity,Reader reader){this.activity=activity;this.reader=reader;}
    boolean isShowing(){return active!=null;}
    private void cancelTransfer(){
        TerminalFileTransfer.Cancellation current=activeTransfer;
        activeTransfer=null;
        if(current!=null)current.cancel();
    }
    private void dismissConfirmation(){
        AlertDialog dialog=confirmationDialog;
        confirmationDialog=null;
        if(dialog!=null){
            try{dialog.dismiss();}catch(RuntimeException ignored){}
        }
    }
    boolean dismiss(){
        dismissConfirmation();
        if(active==null)return false;
        generation++;pageGeneration++;cancelTransfer();if(pending!=null)pending.cancel(true);
        if(owner!=null)owner.setFilePreview(null);
        active.clear();if(active.getParent() instanceof ViewGroup)((ViewGroup)active.getParent()).removeView(active);
        active=null;owner=null;if(pdf!=null){pdf.delete();pdf=null;}pageBusy=false;return true;
    }
    boolean open(String target,TerminalView source){
        if(target==null||target.isEmpty())return false;
        if(TerminalLinks.isSystemUri(target)){openSystem(Uri.parse(target));return true;}
        String path=target;Uri uri=Uri.parse(target);
        if("file".equalsIgnoreCase(uri.getScheme())){
            String host=uri.getHost();if(host!=null&&!host.isEmpty()&&!host.equalsIgnoreCase("localhost")){message(com.termux.terminal.LumaLang.tr("链接指向其他主机","Link points to another host"));return true;}path=uri.getPath();
        }
        if(path==null||path.isEmpty()||path.indexOf('\0')>=0)return false;
        path=path.replaceFirst("(?::[0-9]+(?::[0-9]+)?(?:[-–][0-9]+(?::[0-9]+)?)?|#L[0-9]+(?:C[0-9]+)?(?:-L?[0-9]+(?:C[0-9]+)?)?)$","");
        if(closed||activity.isDestroyed())return true;
        dismiss();cancelTransfer();owner=source;fontSize=source.getTextSize();palette=source.getTerminalPalette();
        active=new TerminalPreviewView(activity,source,this::dismiss);owner.setFilePreview(active);
        ((FrameLayout)activity.findViewById(android.R.id.content)).addView(active,new FrameLayout.LayoutParams(-1,-1));
        showMessage(com.termux.terminal.LumaLang.tr("正在打开…","Opening…"));final int ticket=++generation;
        final String requested=path,name=new File(path).getName();
        final boolean image=TerminalFileTypes.isRasterImageName(name),document=TerminalDocuments.isText(name),isPdf=TerminalFileTypes.isPdfName(name),knownBinary=TerminalFileTypes.isKnownBinaryName(name);
        final int pid=source.getCurrentSession()==null ? 0 : source.getCurrentSession().getPid();
        final int width=source.getWidth(),height=source.getHeight(),textSize=fontSize,columns=source.getFilePreviewColumns();final int[] colors=palette.clone();
        final TerminalFileTransfer.Cancellation transfer=new TerminalFileTransfer.Cancellation();
        activeTransfer=transfer;
        pending=worker.submit(()->{
            File staged=null;
            TerminalFileTransfer.Cancellation previous=TerminalFileTransfer.bindCancellation(transfer);
            try{
                if(transfer.isCancelled()||Thread.currentThread().isInterrupted())return;
                File dir=new File(activity.getCacheDir(),"terminal-open");if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException(com.termux.terminal.LumaLang.tr("无法创建预览缓存","Failed to create preview cache"));
                staged=File.createTempFile("open-",".data",dir);
                reader.copy(requested,pid,staged,image ? WallpaperImages.MAX_SOURCE_BYTES : document ? 9L*1024*1024 : 512L*1024*1024,document,columns);
                trim(dir,staged);
                Bitmap bitmap=null;TerminalPreviewScreen.PreparedText text=null;int pages=0;
                if(image)bitmap=WallpaperImages.decode(staged,width,height);
                else if(document)text=TerminalPreviewScreen.prepareText(Files.readAllBytes(staged.toPath()));
                else if(isPdf){TerminalDocuments.PdfPage first=TerminalDocuments.pdf(staged,0,width,height);pages=first.count;bitmap=first.bitmap;}
                else if(!knownBinary&&looksLikeStagedText(staged)){
                    File highlighted=null;
                    try{
                        highlighted=File.createTempFile("open-hl-",".data",dir);
                        reader.copy(requested,pid,highlighted,9L*1024*1024,true,columns);
                        text=TerminalPreviewScreen.prepareText(Files.readAllBytes(highlighted.toPath()));
                    }catch(IOException ignored){
                        String fallback=new String(Files.readAllBytes(staged.toPath()),StandardCharsets.UTF_8).replace("\r\n","\n").replace("\n","\r\n");
                        text=TerminalPreviewScreen.prepareText(fallback.getBytes(StandardCharsets.UTF_8));
                    }finally{
                        if(highlighted!=null)highlighted.delete();
                    }
                }
                final File result=staged;final Bitmap decoded=bitmap;final TerminalPreviewScreen.PreparedText prepared=text;final int count=pages;
                activity.runOnUiThread(()->{
                    if(!current(ticket)){result.delete();return;}
                    if(decoded!=null||prepared!=null){
                        TerminalPreviewScreen screen=new TerminalPreviewScreen(textSize,colors);
                        if(decoded!=null)screen.image(decoded);else screen.text(prepared);
                        active.show(screen);if(isPdf){pdf=result;page=requestedPage=0;pageCount=count;active.pageHandler(this::changePage);}else result.delete();
                    }else{dismiss();openExternal(result,name);}
                });
            }catch(Exception e){
                if(staged!=null)staged.delete();
                if(!transfer.isCancelled()){
                    activity.runOnUiThread(()->{if(current(ticket))showMessage("\033[31m"+(e.getMessage()==null ? com.termux.terminal.LumaLang.tr("无法打开文件","Failed to open file") : e.getMessage())+"\033[0m");});
                }
            }finally{
                TerminalFileTransfer.bindCancellation(previous);
            }
        });return true;
    }
    private static boolean looksLikeStagedText(File file){
        long size=file.length();
        if(size<=0||size>TerminalDocuments.MAX_TEXT_BYTES)return false;
        byte[] sample=new byte[(int)Math.min(size,8192L)];
        try(InputStream in=new FileInputStream(file)){
            int total=0,n;
            while(total<sample.length&&(n=in.read(sample,total,sample.length-total))!=-1)total+=n;
            return TerminalFileTypes.looksLikeText(sample,total);
        }catch(IOException ignored){
            return false;
        }
    }
    private boolean current(int ticket){return !closed&&!activity.isDestroyed()&&active!=null&&ticket==generation;}
    private void showMessage(String message){
        if(active==null)return;TerminalPreviewScreen screen=new TerminalPreviewScreen(fontSize,palette);
        screen.text(message.replace("\n","\r\n").getBytes(StandardCharsets.UTF_8));active.show(screen);
    }
    private void changePage(int delta){
        int index=(pageBusy?requestedPage:page)+delta;if(pdf==null||index<0||index>=pageCount)return;
        requestedPage=index;pageBusy=true;if(pending!=null)pending.cancel(true);
        final int ticket=generation,pageTicket=++pageGeneration,size=fontSize,width=owner.getWidth(),height=owner.getHeight();final File file=pdf;final int[]colors=palette.clone();
        pending=worker.submit(()->{
            try{TerminalDocuments.PdfPage result=TerminalDocuments.pdf(file,index,width,height);
                activity.runOnUiThread(()->{if(!current(ticket)||pageTicket!=pageGeneration)return;
                    TerminalPreviewScreen screen=new TerminalPreviewScreen(size,colors);screen.image(result.bitmap);page=index;pageBusy=false;active.show(screen);
                });
            }catch(Exception e){activity.runOnUiThread(()->{if(current(ticket)&&pageTicket==pageGeneration){pageBusy=false;requestedPage=page;showMessage(com.termux.terminal.LumaLang.tr("无法预览此页","Unable to preview this page"));}});}
        });
    }
    private void openSystem(Uri uri){
        if(closed||activity.isFinishing()||activity.isDestroyed()||uri==null)return;
        String scheme=uri.getScheme()==null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        Intent intent=TerminalSystemLinks.intent(uri);
        if("http".equals(scheme)||"https".equals(scheme)){
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            launchSystemIntent(intent);
            return;
        }
        confirmAction(
            com.termux.terminal.LumaLang.tr("打开外部链接","Open external link"),
            com.termux.terminal.LumaLang.tr("协议：","Scheme: ")+scheme+"\n"+uri.toString(),
            com.termux.terminal.LumaLang.tr("打开","Open"),
            ()->launchSystemIntent(intent),
            null
        );
    }
    private void launchSystemIntent(Intent intent){
        try{activity.startActivity(intent);}catch(ActivityNotFoundException|SecurityException e){message(com.termux.terminal.LumaLang.tr("没有可打开此链接的应用，或系统未允许访问","No app can open this link, or access was denied"));}
    }
    private void openExternal(File file,String name){
        if(name.toLowerCase(Locale.ROOT).endsWith(".apk")){
            boolean needsPermission=!activity.getPackageManager().canRequestPackageInstalls();
            String detail=needsPermission
                ? com.termux.terminal.LumaLang.tr("将请求允许安装应用并打开安装器：\n","Will request install permission and open installer for:\n")+name
                : com.termux.terminal.LumaLang.tr("将使用系统安装器打开：\n","Will open system installer for:\n")+name;
            confirmAction(
                com.termux.terminal.LumaLang.tr("确认安装应用","Confirm app install"),
                detail,
                com.termux.terminal.LumaLang.tr("继续","Continue"),
                ()->proceedApkExternal(file,name),
                file::delete
            );
            return;
        }
        launchExternal(file,name);
    }
    private void proceedApkExternal(File file,String name){
        if(!activity.getPackageManager().canRequestPackageInstalls()){
            if(pendingInstall!=null)pendingInstall.delete();pendingInstall=file;pendingInstallName=name;
            message(com.termux.terminal.LumaLang.tr("请允许 Luma 安装应用，返回后继续打开安装器","Allow Luma to install apps, then return to continue"));
            try{activity.startActivityForResult(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:"+activity.getPackageName())),INSTALL_PERMISSION_REQUEST);}
            catch(ActivityNotFoundException e){message(com.termux.terminal.LumaLang.tr("无法打开安装权限设置","Failed to open install permission settings"));pendingInstall=null;pendingInstallName=null;file.delete();}return;
        }
        launchExternal(file,name);
    }
    private void launchExternal(File file,String name){
        Uri uri=new Uri.Builder().scheme("content").authority(activity.getPackageName()+".terminal-files").appendPath(file.getName()).appendPath(name).build();
        Intent intent=new Intent(Intent.ACTION_VIEW).setDataAndType(uri,TerminalFileProvider.mime(name)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);intent.setClipData(ClipData.newRawUri(name,uri));
        try{activity.startActivity(intent);}catch(ActivityNotFoundException|SecurityException e){message(com.termux.terminal.LumaLang.tr("没有可打开此类文件的应用，或系统未允许访问","No app can open this file type, or access was denied"));}
    }
    private void confirmAction(String title,String body,String positiveLabel,Runnable onConfirm,Runnable onCancel){
        dismissConfirmation();
        if(closed||activity.isFinishing()||activity.isDestroyed()){
            if(onCancel!=null)onCancel.run();
            return;
        }
        boolean[] confirmed={false};
        AlertDialog dialog=new AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(body)
            .setPositiveButton(positiveLabel,(d,w)->{
                confirmed[0]=true;
                onConfirm.run();
            })
            .setNegativeButton(com.termux.terminal.LumaLang.tr("取消","Cancel"),null)
            .create();
        dialog.setOnDismissListener(d->{
            if(confirmationDialog==dialog)confirmationDialog=null;
            if(!confirmed[0]&&onCancel!=null)onCancel.run();
        });
        confirmationDialog=dialog;
        dialog.show();
    }
    boolean onActivityResult(int request,int result,Intent data){
        if(request!=INSTALL_PERMISSION_REQUEST)return false;File file=pendingInstall;String name=pendingInstallName;pendingInstall=null;pendingInstallName=null;
        if(file!=null){if(activity.getPackageManager().canRequestPackageInstalls())launchExternal(file,name);else{file.delete();message(com.termux.terminal.LumaLang.tr("未允许安装应用","App installation permission not granted"));}}return true;
    }
    private void trim(File dir,File keep){
        trim(dir,keep,pendingInstall,pdf,System.currentTimeMillis(),CACHE_BUDGET_BYTES);
    }
    static void trim(File dir,File keep,File pendingInstall,File activePdf,long nowMs,long budgetBytes){
        File[]files=dir.listFiles((d,n)->n.startsWith("open-")&&!n.startsWith("open-media-"));
        if(files==null)return;
        List<File> recentInactive=new ArrayList<>();
        long inactiveBytes=0L;
        for(File f:files){
            if(f.equals(keep)||f.equals(pendingInstall)||f.equals(activePdf))continue;
            long modified=f.lastModified();
            if(modified<=0L||nowMs-modified>=RECENT_FILE_WINDOW_MS){
                f.delete();
            }else{
                recentInactive.add(f);
                inactiveBytes+=Math.max(0L,f.length());
            }
        }
        if(inactiveBytes>budgetBytes){
            recentInactive.sort(Comparator.comparingLong(File::lastModified));
            for(File f:recentInactive){
                if(inactiveBytes<=budgetBytes)break;
                long size=Math.max(0L,f.length());
                if(f.delete())inactiveBytes-=size;
            }
        }
    }
    private void message(String text){Toast.makeText(activity,text,Toast.LENGTH_LONG).show();}
    @Override public void close(){
        closed=true;dismiss();cancelTransfer();if(pending!=null)pending.cancel(true);
        if(pendingInstall!=null){pendingInstall.delete();pendingInstall=null;}
        File[]files=new File(activity.getCacheDir(),"terminal-open").listFiles((d,n)->n.startsWith("open-")&&!n.startsWith("open-media-"));
        if(files!=null)for(File f:files)f.delete();
        worker.shutdownNow();
    }
}
