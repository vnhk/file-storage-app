package com.bervan.filestorage.config;

import com.bervan.logging.JsonLogger;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class FileUploadLoggingConfiguration implements WebMvcConfigurer {
    private final JsonLogger log = JsonLogger.getLogger(getClass(), "file-storage");

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                        Object handler, Exception exception) {
                if (response.getStatus() < 400) return;

                long contentLength = request.getContentLengthLong();
                if (exception != null) {
                    log.error("File upload request failed: method={}, uri={}, status={}, contentType={}, contentLength={}",
                            request.getMethod(), request.getRequestURI(), response.getStatus(),
                            request.getContentType(), contentLength, exception);
                } else {
                    log.warn("File upload request returned an error: method={}, uri={}, status={}, contentType={}, contentLength={}",
                            request.getMethod(), request.getRequestURI(), response.getStatus(),
                            request.getContentType(), contentLength);
                }
            }
        }).addPathPatterns("/api/files/upload");
    }
}
