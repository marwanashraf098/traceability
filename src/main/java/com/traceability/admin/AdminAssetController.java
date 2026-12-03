package com.traceability.admin;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.concurrent.TimeUnit;

/**
 * Serves the admin panel's own build ({@code vite.admin.config.ts} → {@code classpath:admin-static/}, which is NOT
 * under {@code static/}, so Spring's default resource handler never serves it on any host). Reached only through the
 * admin chain, whose {@link AdminHostFilter} has already refused every host but ADMIN_HOST; checked here again.
 *
 * <p>{@code /admin.html} — the shell (nginx rewrites every admin-host page path to it), no-store.
 * {@code /admin-assets/<file>} — hashed bundles, cached for a year. One flat level only: no {@code ..}, no
 * sub-directories.
 *
 * <p>Also: any other {@code /admin-api/**} path is a plain 404 here (never the merchant SPA).
 */
@RestController
public class AdminAssetController {

    private static final String ROOT = "admin-static/";

    private final AdminSettings settings;

    public AdminAssetController(AdminSettings settings) {
        this.settings = settings;
    }

    @GetMapping("/admin.html")
    public ResponseEntity<Resource> shell(HttpServletRequest req) {
        if (!settings.isAdminHost(req.getHeader("Host"))) return ResponseEntity.notFound().build();
        Resource r = new ClassPathResource(ROOT + "admin.html");
        if (!r.exists()) return ResponseEntity.notFound().build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.TEXT_HTML).body(r);
    }

    @GetMapping("/admin-assets/{file:[A-Za-z0-9][A-Za-z0-9._-]*}")
    public ResponseEntity<Resource> asset(@PathVariable String file, HttpServletRequest req) {
        if (!settings.isAdminHost(req.getHeader("Host")) || file.contains("..")) {
            return ResponseEntity.notFound().build();
        }
        Resource r = new ClassPathResource(ROOT + "admin-assets/" + file);
        if (!r.exists()) return ResponseEntity.notFound().build();
        MediaType type = MediaTypeFactory.getMediaType(file).orElse(MediaType.APPLICATION_OCTET_STREAM);
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(365, TimeUnit.DAYS).cachePublic().immutable())
                .contentType(type).body(r);
    }

    @RequestMapping({AdminEndpoints.BASE, AdminEndpoints.BASE + "/**"})
    public ResponseEntity<Void> unknownApi() {
        return ResponseEntity.notFound().build();
    }
}
