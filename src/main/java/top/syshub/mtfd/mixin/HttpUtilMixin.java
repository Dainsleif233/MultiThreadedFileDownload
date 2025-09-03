package top.syshub.mtfd.mixin;

import com.google.common.hash.HashCode;
import com.google.common.hash.HashFunction;
import net.minecraft.util.HttpUtil;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import top.syshub.mtfd.MultiThreadDownloader;

import java.net.Proxy;
import java.net.URL;
import java.nio.file.Path;
import java.util.Map;

@Mixin(HttpUtil.class)
public abstract class HttpUtilMixin {
    /**
     * @author Dainsleif
     * @reason Download files with multithreading.
     */
    @Overwrite
    public static Path downloadFile(
            Path path,
            URL uRL,
            Map<String, String> map,
            HashFunction hashFunction,
            @Nullable HashCode hashCode,
            int i,
            Proxy proxy,
            HttpUtil.DownloadProgressListener downloadProgressListener
    ) {
        return MultiThreadDownloader.downloadFile(path, uRL, map, hashFunction, hashCode, i, proxy, downloadProgressListener);
    }
}
