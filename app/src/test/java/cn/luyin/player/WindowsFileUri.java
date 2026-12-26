package cn.luyin.player;

import android.net.Uri;
import java.io.File;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * API 29 assumes all absolute paths start with '/'. On Windows its fromFile() otherwise
 * serializes the entire drive path as the authority, leaving an empty path after parse().
 * Use the same leading slash as newer Android SDKs. No provider or file I/O is mocked.
 */
@Implements(value=Uri.class,maxSdk=29)
public class WindowsFileUri {
    @Implementation protected static Uri fromFile(File file){
        String path=file.getAbsolutePath();
        if(File.separatorChar=='\\'&&!path.startsWith("/"))path="/"+path;
        return Uri.parse("file://"+Uri.encode(path,"/"));
    }
}
