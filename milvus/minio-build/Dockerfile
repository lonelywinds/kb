# minio 本地构建镜像（国内所有 registry 通道均不分发 minio 官方镜像，AGPL 白名单排除）
# 二进制来源：dl.minio.org.cn archive，sha256 已与官方 checksum 对拍
#   eef6581f6509f43ece007a6f2eb4c5e3ce41498c8956e919a7ac7b4b170fa431
FROM alpine:3.20
COPY minio /usr/local/bin/minio
RUN chmod +x /usr/local/bin/minio \
    && apk add --no-cache ca-certificates
EXPOSE 9000 9001
ENTRYPOINT ["minio"]
CMD ["server", "/data", "--console-address", ":9001"]
