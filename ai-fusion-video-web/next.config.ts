import type { NextConfig } from "next";

const developmentBackendUrl = process.env.DEV_BACKEND_URL?.trim().replace(/\/+$/, "");

if (process.env.NODE_ENV === "development" && !developmentBackendUrl) {
  throw new Error(
    "本地开发必须配置 DEV_BACKEND_URL，请检查 ai-fusion-video-web/.env.development",
  );
}

const nextConfig: NextConfig = {
  reactStrictMode: true,
  output: "standalone",
  experimental: {
    // Next.js 16 会对 proxy/rewrite 的请求体做内存克隆，默认上限 10MB，
    // 超出部分被静默截断，后端 multipart 解析会报 EOFException（上传大文件失败）。
    // 与后端 spring.servlet.multipart.max-file-size=100MB 对齐。
    proxyClientMaxBodySize: "100mb",
    // dev 代理默认 30 秒超时（proxyTimeout）。大视频上传到 OSS 耗时可能超过
    // 30 秒（实测 20MB 约 45 秒），超时会被代理中断返回 500，而后端实际已上传成功。
    // 与后端 S3 apiCallTimeout（10 分钟）对齐，改为 10 分钟。
    proxyTimeout: 10 * 60 * 1000,
  },
  // Development API rewrites proxy SSE through Next.js. Disable compression
  // there so incremental events are flushed instead of buffered by gzip.
  compress: process.env.NODE_ENV !== "development",
  async rewrites() {
    if (process.env.NODE_ENV !== "development") {
      return [];
    }

    return [
      {
        source: "/api/:path*",
        destination: `${developmentBackendUrl!}/api/:path*`,
      },
      {
        source: "/media/:path*",
        destination: `${developmentBackendUrl!}/media/:path*`,
      },
    ];
  },
  async headers() {
    return [
      {
        source: "/runtime-config.js",
        headers: [
          {
            key: "Cache-Control",
            value: "no-store, max-age=0",
          },
        ],
      },
    ];
  },
};

export default nextConfig;

