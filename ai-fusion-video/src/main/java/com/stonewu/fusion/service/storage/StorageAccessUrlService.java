package com.stonewu.fusion.service.storage;

import cn.hutool.core.util.StrUtil;
import com.stonewu.fusion.common.BusinessException;
import com.stonewu.fusion.entity.storage.StorageConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;

import jakarta.annotation.PreDestroy;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 把存储里的对象地址换成「外部服务可访问」的地址。
 * <p>
 * 模型服务拿到 URL 后要自己下载视频/图片，私有桶的裸地址对它一律是
 * AccessDenied（实测阿里云 OSS 返回 {@code You have no right to access this object
 * because of bucket acl}），反推就会以一次没有说明的失败告终。
 * 这里对能识别出归属的 S3 配置生成预签名 GET 地址；识别不出或签名失败时原样返回，
 * 不因为签名问题阻断主流程。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class StorageAccessUrlService {

    private final StorageConfigService storageConfigService;
    private final S3StorageConfigResolver configResolver;

    private final Map<String, S3Presigner> presigners = new ConcurrentHashMap<>();

    /**
     * @param url 存储里记录的地址
     * @param ttl 预签名有效期，应覆盖一次模型调用的完整耗时
     * @return 外部服务可访问的地址
     */
    public String toAccessibleUrl(String url, Duration ttl) {
        if (StrUtil.isBlank(url)) {
            return url;
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            return url;
        }
        String host = uri.getHost();
        if (host == null) {
            return url;
        }

        for (StorageConfig config : storageConfigService.getEnabledList()) {
            if (!StorageTypes.S3.equals(config.getType())) {
                continue;
            }
            ResolvedS3StorageConfig resolved;
            try {
                resolved = configResolver.resolve(config);
            } catch (BusinessException e) {
                continue;
            }
            String objectKey = matchObjectKey(resolved, uri, host);
            if (objectKey == null) {
                continue;
            }
            try {
                String signed = presign(resolved, objectKey, ttl);
                log.info("[StorageAccess] 私有桶地址已签名: bucket={}, ttl={}s", resolved.bucketName(), ttl.toSeconds());
                return signed;
            } catch (Exception e) {
                log.warn("[StorageAccess] 预签名失败，回退原始地址: bucket={}, error={}",
                        resolved.bucketName(), e.getMessage());
                return url;
            }
        }
        return url;
    }

    /** 判断这个地址是否属于该配置，属于则返回对象 key */
    private String matchObjectKey(ResolvedS3StorageConfig config, URI uri, String host) {
        // 自定义域名 / CDN 视为已可公开访问，不做签名
        if (StrUtil.isNotBlank(config.customDomain())) {
            return null;
        }
        if (StrUtil.isBlank(config.endpoint())) {
            return null;
        }
        URI endpoint = URI.create(config.endpoint());
        String endpointHost = endpoint.getHost();
        String path = StrUtil.nullToEmpty(uri.getPath());

        String virtualHostPrefix = config.bucketName() + "." + endpointHost;
        if (host.equalsIgnoreCase(virtualHostPrefix)) {
            return decodeKey(path);
        }
        if (config.pathStyleAccessEnabled() && host.equalsIgnoreCase(endpointHost)) {
            String bucketPath = "/" + config.bucketName() + "/";
            if (path.startsWith(bucketPath)) {
                return decodeKey(path.substring(bucketPath.length()));
            }
        }
        return null;
    }

    /** 本地生成的 key 只含 UUID 与扩展名，直接解码即可 */
    private String decodeKey(String path) {
        String key = path.replaceAll("^/+", "");
        return URLDecoder.decode(key, StandardCharsets.UTF_8);
    }

    private String presign(ResolvedS3StorageConfig config, String objectKey, Duration ttl) {
        S3Presigner presigner = presigners.computeIfAbsent(cacheKey(config), ignored -> build(config));
        GetObjectRequest objectRequest = GetObjectRequest.builder()
                .bucket(config.bucketName())
                .key(objectKey)
                .build();
        return presigner.presignGetObject(GetObjectPresignRequest.builder()
                        .signatureDuration(ttl)
                        .getObjectRequest(objectRequest)
                        .build())
                .url()
                .toString();
    }

    private S3Presigner build(ResolvedS3StorageConfig config) {
        String region = StrUtil.isNotBlank(config.signingRegion()) ? config.signingRegion()
                : StrUtil.blankToDefault(config.region(), "us-east-1");
        S3Presigner.Builder builder = S3Presigner.builder()
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(config.accessKey(), config.secretKey())))
                .region(Region.of(region))
                .serviceConfiguration(S3Configuration.builder()
                        .pathStyleAccessEnabled(config.pathStyleAccessEnabled())
                        .chunkedEncodingEnabled(config.chunkedEncodingEnabled())
                        .build());
        if (StrUtil.isNotBlank(config.endpoint())) {
            builder.endpointOverride(URI.create(config.endpoint()));
        }
        return builder.build();
    }

    private String cacheKey(ResolvedS3StorageConfig config) {
        return config.provider() + "|" + config.endpoint() + "|" + config.bucketName()
                + "|" + config.accessKey() + "|" + config.pathStyleAccessEnabled();
    }

    @PreDestroy
    public void closeAll() {
        presigners.values().forEach(S3Presigner::close);
        presigners.clear();
    }
}
