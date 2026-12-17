package com.hengshucredit.rule.server.auth;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/** 在项目请求签名校验前缓存原始报文字节，使验签和后续消息转换可以各自从头读取，最多接收 5 MiB。 */
public class CachedBodyHttpServletRequest extends HttpServletRequestWrapper {

    public static final int MAX_BODY_SIZE = 5 * 1024 * 1024;
    public static final String CACHED_BODY_ATTRIBUTE = CachedBodyHttpServletRequest.class.getName() + ".body";

    private final byte[] cachedBody;

    /**
     * 读取原始输入流并在请求属性中保存副本，超过上限时抛出请求过大异常。
     *
     * @param request 尚未消费请求体的 Servlet 请求
     * @throws IOException 读取请求正文失败
     */
    public CachedBodyHttpServletRequest(HttpServletRequest request) throws IOException {
        super(request);
        this.cachedBody = readBody(request.getInputStream());
        request.setAttribute(CACHED_BODY_ATTRIBUTE, this.cachedBody.clone());
    }

    /**
     * 供验签逻辑读取缓存报文，不允许修改内部数组。
     *
     * @return 原始请求字节的独立副本
     */
    public byte[] getCachedBody() {
        return cachedBody.clone();
    }

    /**
     * 优先从当前包装器取原文，经过其他包装时回查请求属性。
     *
     * @param request 需要核验正文的请求，可为空
     * @return 缓存内容副本，未缓存时返回 null
     */
    public static byte[] cachedBody(HttpServletRequest request) {
        if (request instanceof CachedBodyHttpServletRequest cached) {
            return cached.getCachedBody();
        }
        Object value = request == null ? null : request.getAttribute(CACHED_BODY_ATTRIBUTE);
        return value instanceof byte[] bytes ? bytes.clone() : null;
    }

    /**
     * 为每次读取创建独立的内存流，重复读取不消耗原 Servlet 流。
     *
     * @return 从报文起始位置开始的同步输入流
     */
    @Override
    public ServletInputStream getInputStream() {
        ByteArrayInputStream input = new ByteArrayInputStream(cachedBody);
        return new ServletInputStream() {
            /**
             * 判断本次读取是否耗尽缓存。
             *
             * @return 剩余字节数为零时为 true
             */
            @Override
            public boolean isFinished() {
                return input.available() == 0;
            }

            /**
             * 声明内存数据可同步读取。
             *
             * @return 始终为 true
             */
            @Override
            public boolean isReady() {
                return true;
            }

            /**
             * 保留 Servlet 监听器接口，此内存流不注册异步回调。
             *
             * @param readListener 调用方传入的监听器，当前实现忽略
             */
            @Override
            public void setReadListener(ReadListener readListener) {
            }

            /**
             * 消费当前流中的一个字节。
             *
             * @return 无符号字节值，读到末尾返回 -1
             */
            @Override
            public int read() {
                return input.read();
            }
        };
    }

    /**
     * 按请求声明的字符集重新打开文本读取器，未声明时使用 UTF-8。
     *
     * @return 从缓存起点读取的字符流
     */
    @Override
    public BufferedReader getReader() {
        String encoding = getCharacterEncoding();
        Charset charset = encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
        return new BufferedReader(new InputStreamReader(getInputStream(), charset));
    }

    /**
     * 分块读取并累计实际字节数，没有 Content-Length 时同样执行大小校验。
     *
     * @param input 原始请求的二进制输入流
     * @return 完整报文字节，超过上限时终止读取并抛出异常
     * @throws IOException 读取请求正文失败
     */
    private byte[] readBody(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) >= 0) {
            total += read;
            if (total > MAX_BODY_SIZE) {
                throw new RequestBodyTooLargeException();
            }
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }
}
