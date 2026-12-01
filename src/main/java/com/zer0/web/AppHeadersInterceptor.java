package com.zer0.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * The app's own routes (sign-in, /me, /admin, OIDC, Slack, health, errors): no framing and no referrer, so codes and
 * tokens in URLs stay private and the sign-in pages cannot be clickjacked. Their HTML pages add a strict CSP
 * ({@link Html}). The website ({@link StaticSiteController}) gets neither, as on GitHub Pages.
 */
@Configuration
public class AppHeadersInterceptor implements HandlerInterceptor, WebMvcConfigurer {

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod method && method.getBeanType() == StaticSiteController.class)) {
            response.setHeader("X-Frame-Options", "DENY");
            response.setHeader("Referrer-Policy", "no-referrer");
        }
        return true;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this);
    }
}
