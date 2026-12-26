# 联网构建时刷新并加载验签。空 signatures 卷从此镜像初始化，离线机不运行 freshclam。
ARG CLAMAV_IMAGE=clamav/clamav:1.4
FROM ${CLAMAV_IMAGE}
RUN freshclam --stdout --no-dns --checks=1 \
    && cd /var/lib/clamav \
    && test -s main.cvd \
    && (test -s daily.cvd || test -s daily.cld) \
    && (test -s bytecode.cvd || test -s bytecode.cld) \
    && clamscan --version \
    && echo 'tianshu offline smoke test' | clamscan - \
    && rm -f freshclam.dat
