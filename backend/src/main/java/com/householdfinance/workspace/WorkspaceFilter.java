package com.householdfinance.workspace;

import com.householdfinance.access.AccessContext;
import com.householdfinance.access.AccessService;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** All backend routes fail closed, including legacy paths and servlet error dispatch. */
@Component @Order(Ordered.HIGHEST_PRECEDENCE)
public class WorkspaceFilter extends OncePerRequestFilter {
    private static final Set<String> PASSIVE_READS = Set.of(
        "/api/workspace/status", "/api/access/me", "/api/contracts/alerts");
    private record Session(Instant created, Instant seen, String userId, long revision, Instant verified,
                           String transport, String id, String device, Instant leaseUntil) {}
    private AccessService users;
    private HomeTransport home;
    private final Map<String, Session> sessions = new HashMap<>();
    private final byte[] passwordHash;
    private final byte[] salt = BackupCrypto.random(16);
    private final Set<String> origins;
    private final Clock clock;
    private final boolean configured;
    private int attempts;
    private Instant attemptWindow = Instant.EPOCH;
    private record Attempts(Instant start,int count) {}
    private final Map<String,Attempts> namedAttempts=new HashMap<>();
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock(true);
    @org.springframework.beans.factory.annotation.Autowired
    public WorkspaceFilter(@Value("${workspace.password:}") String password,
            @Value("${workspace.origins:http://127.0.0.1:5173,http://localhost:5173}") String origins, AccessService users, Optional<HomeTransport> home) {
        this(password, origins, users, home.orElse(null));
    }
    WorkspaceFilter(String password, String origins, AccessService users, HomeTransport home) {
        this(password, origins, Clock.systemUTC());
        this.users = users;
        this.home = home;
    }
    public WorkspaceFilter(String password, String origins) {
        this(password, origins, Clock.systemUTC());
    }
    WorkspaceFilter(String password, String origins, Clock clock) {
        this.clock = clock;
        configured = password.length() >= 16 && password.length() <= 256;
        passwordHash = configured ? BackupCrypto.derive(password, salt) : new byte[32];
        this.origins = Set.copyOf(Arrays.asList(origins.split(",")));
    }
    public boolean configured() { return users==null?configured:users.configured(); }
    public synchronized boolean authenticated(HttpServletRequest request) {
        Instant now = clock.instant();
        sessions.entrySet().removeIf(e -> expired(e.getValue(), now));
        String token = token(request);
        Session session = sessions.get(token);
        if (session == null || !session.transport().equals(transport(request))) return false;
        if (users != null && users.active(session.userId(),session.revision()) == null) { sessions.remove(token); return false; }
        boolean passiveRead = request.getRequestURI().equals("/api/workspace/presence") || PASSIVE_READS.contains(request.getRequestURI())
            && ("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod()));
        Instant seen = passiveRead ? session.seen() : now;
        sessions.put(token, new Session(session.created(), seen, session.userId(), session.revision(),session.verified(),session.transport(),session.id(),session.device(),session.leaseUntil()));
        return true;
    }
    private String transport(HttpServletRequest request) {
        return home!=null && home.accepts(request) ? home.origin() : "loopback";
    }
    private String device(HttpServletRequest request) {
        String ua=Objects.toString(request.getHeader("User-Agent"),"");
        if(ua.contains("Android")) return "Android browser";
        if(ua.contains("Windows")) return "Windows browser";
        return "Other browser";
    }
    /** Only explicit foreground presence extends a home session. Ordinary reads never do. */
    public synchronized boolean renewHomeLease(HttpServletRequest request) {
        if(!authenticated(request)) return false;
        String token=token(request); Session s=sessions.get(token);
        if(s.leaseUntil()!=null) sessions.put(token,new Session(s.created(),s.seen(),s.userId(),s.revision(),
            s.verified(),s.transport(),s.id(),s.device(),clock.instant().plusSeconds(30)));
        return true;
    }
    public record DeviceSession(String id,String device,String connection,Instant created,Instant seen,boolean current) {}
    public synchronized List<DeviceSession> devices(HttpServletRequest request) {
        if(!authenticated(request)) return List.of();
        String current=token(request); Session own=sessions.get(current); Instant now=clock.instant();
        sessions.entrySet().removeIf(e->expired(e.getValue(),now));
        return sessions.entrySet().stream().filter(e->e.getValue().userId().equals(own.userId()))
            .map(e->{var s=e.getValue();return new DeviceSession(s.id(),s.device(),s.transport().equals("loopback")?"Local":"Home HTTPS",s.created(),s.seen(),e.getKey().equals(current));})
            .sorted(Comparator.comparing(DeviceSession::created).reversed()).toList();
    }
    public synchronized boolean revokeDevice(HttpServletRequest request,String id) {
        var actor=actor(request);
        if(actor==null || !recent(request)) return false;
        return sessions.entrySet().removeIf(e->e.getValue().userId().equals(actor.id()) && e.getValue().id().equals(id));
    }
    private boolean expired(Session s, Instant now) {
        return (s.leaseUntil()!=null && !now.isBefore(s.leaseUntil())) || !now.isBefore(s.seen().plusSeconds(1800)) || !now.isBefore(s.created().plusSeconds(28800));
    }
    public synchronized String sessionBinding(HttpServletRequest request) {
        if (!authenticated(request)) throw new IllegalArgumentException("Unlock the workspace before connecting");
        try { return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token(request).getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private String token(HttpServletRequest request) {
        if (request.getCookies() != null) for (Cookie c : request.getCookies()) if (c.getName().equals("workspace_session")) return c.getValue();
        return "";
    }
    public synchronized int login(String password, HttpServletRequest request, HttpServletResponse response) {
        return login(null,password,request,response);
    }
    public synchronized int login(String username,String password, HttpServletRequest request, HttpServletResponse response) {
        if (!configured()) return 503;
        Instant now = clock.instant();
        if (!now.isBefore(attemptWindow.plusSeconds(60))) { attempts = 0; attemptWindow = now; }
        String login=Objects.toString(username,"owner").strip().toLowerCase(Locale.ROOT);
        if(login.length()>40)return 401;
        if(users==null){if (attempts >= 5) return 429;attempts++;}
        else {
            namedAttempts.entrySet().removeIf(e -> !now.isBefore(e.getValue().start().plusSeconds(60)));
            if(namedAttempts.size()>=100&&!namedAttempts.containsKey(login))return 429;
            var a=namedAttempts.getOrDefault(login,new Attempts(now,0));
            if(a.count()>=5)return 429;
            namedAttempts.put(login,new Attempts(a.start(),a.count()+1));
        }
        AccessContext.Actor actor=users==null?null:users.authenticate(username,password);
        if (users!=null ? actor==null : password == null || password.length() > 256 || !MessageDigest.isEqual(passwordHash, BackupCrypto.derive(password, salt))) return 401;
        attempts = 0;
        namedAttempts.remove(login);
        sessions.entrySet().removeIf(e -> expired(e.getValue(), now));
        if (sessions.size() >= 32) return 429;
        if(authenticated(request)) sessions.remove(token(request));
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(BackupCrypto.random(32));
        String transport=transport(request);
        sessions.put(token, new Session(now, now,actor==null?"owner":actor.id(),actor==null?0:actor.revision(),now,transport,UUID.randomUUID().toString(),device(request),
            transport.equals("loopback")?null:now.plusSeconds(30)));
        cookie(response, token, request.isSecure(), 28800);
        return 204;
    }
    public synchronized void logout(HttpServletRequest request, HttpServletResponse response) {
        if(authenticated(request)) sessions.remove(token(request)); cookie(response, "", request.isSecure(), 0);
    }
    public synchronized AccessContext.Actor actor(HttpServletRequest request) {
        if(!authenticated(request))return null;
        var s=sessions.get(token(request));
        return users==null?new AccessContext.Actor("owner","owner",Set.of("ADMIN","EDITOR","READER"),0,true):users.active(s.userId(),s.revision());
    }
    public synchronized boolean recent(HttpServletRequest request) {
        var s=sessions.get(token(request));return s!=null&&s.transport().equals(transport(request))&&clock.instant().isBefore(s.verified().plusSeconds(300));
    }
    public synchronized boolean reauthenticate(HttpServletRequest request,String password) {
        var a=actor(request);if(a==null||users==null)return false;
        Instant now=clock.instant();String key="reauth:"+a.id();var count=namedAttempts.getOrDefault(key,new Attempts(now,0));
        if(!now.isBefore(count.start().plusSeconds(60)))count=new Attempts(now,0);
        if(count.count()>=5)return false;
        namedAttempts.put(key,new Attempts(count.start(),count.count()+1));
        if(!users.verifies(a.id(),password)){users.audit(a.id(),a.id(),"REAUTH","DENIED");return false;}
        namedAttempts.remove(key);users.audit(a.id(),a.id(),"REAUTH","SUCCESS");
        var s=sessions.get(token(request));sessions.put(token(request),new Session(s.created(),s.seen(),s.userId(),s.revision(),clock.instant(),s.transport(),s.id(),s.device(),s.leaseUntil()));return true;
    }
    public synchronized void revokeAll(){sessions.clear();}
    /** MCP shares the same admission lock as local edits, restore and recovery. */
    public <T> T readSnapshot(java.util.function.Supplier<T> action) {
        var guard=lock.readLock();guard.lock();
        try{return action.get();}finally{guard.unlock();}
    }
    private void cookie(HttpServletResponse response, String token, boolean secure, int maxAge) {
        response.addHeader("Set-Cookie", "workspace_session=" + token + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=" + maxAge + (secure ? "; Secure" : ""));
    }
    @Override protected boolean shouldNotFilterErrorDispatch() { return false; }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws IOException, ServletException {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Content-Security-Policy", "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'");
        boolean remote = !Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1").contains(request.getRemoteAddr());
        boolean homeRequest=home!=null && home.accepts(request);
        if(remote && !homeRequest) { deny(response, 403, "Trusted home HTTPS connection required"); return; }
        String path = request.getRequestURI();
        if(path.contains("%")||path.contains(";")||path.contains("//")){deny(response,400,"Invalid workspace path");return;}
        if(!homeRequest && (!Set.of("localhost", "127.0.0.1", "[::1]", "::1").contains(request.getServerName())
                || request.isSecure())) { deny(response, 403, "Local workspace host required"); return; }
        if(homeRequest && (path.startsWith("/api/banking") || path.startsWith("/api/bank-sandbox")
                || path.startsWith("/bank/") || path.startsWith("/api/mcp")
                || path.equals("/api/workspace/backup") || path.equals("/api/workspace/restore")
                || path.equals("/api/workspace/records") || path.startsWith("/api/workspace/operations"))) { deny(response,403,"Use the local workspace for this operation"); return; }
        String origin = request.getHeader("Origin");
        String fetchSite = request.getHeader("Sec-Fetch-Site");
        boolean callbackNavigation = path.equals("/bank/callback") && request.getMethod().equals("GET") && "navigate".equals(request.getHeader("Sec-Fetch-Mode")) && "document".equals(request.getHeader("Sec-Fetch-Dest"));
        if ((origin != null && !(homeRequest ? home.origin().equals(origin) : allowedOrigin(origin, request))) || ("cross-site".equals(fetchSite) && !callbackNavigation)) { deny(response, 403, "Untrusted workspace origin"); return; }
        if (path.equals("/health") && request.getMethod().equals("GET")) { chain.doFilter(request,response); return; }
        if (path.startsWith("/h2-console")) { deny(response, 404, "Not found"); return; }
        boolean safe = Set.of("GET", "HEAD").contains(request.getMethod());
        if (!safe && !"1".equals(request.getHeader("X-Workspace-Request"))) { deny(response, 403, "Workspace request header required"); return; }
        boolean shell = request.getMethod().equals("GET") && (path.equals("/") || path.equals("/index.html") || path.equals("/bank/callback") || path.matches("/workspaces/[a-z-]+/[a-z-]+") || path.matches("/assets/[A-Za-z0-9_-]+\\.(?:js|css|svg)"));
        boolean publicRoute = shell || (path.equals("/api/workspace/status") && request.getMethod().equals("GET")) || (Set.of("/api/workspace/unlock","/api/access/accept","/api/access/recover").contains(path) && request.getMethod().equals("POST"));
        var guard = safe ? lock.readLock() : lock.writeLock();
        var previousActor=AccessContext.actor();
        guard.lock();
        try {
            if (!publicRoute && (!configured() || !authenticated(request))) { response.setHeader("X-Workspace-Locked", "1"); deny(response, configured() ? 401 : 503, configured() ? "Unlock the workspace" : "Configure WORKSPACE_PASSWORD (16–256 characters) and restart"); return; }
            if(!publicRoute && users!=null){
                var actor=actor(request);
                if(actor==null||!users.permits(path,request.getMethod(),actor)){deny(response,403,"Capability not granted");return;}
                boolean sensitive=!safe&&(path.startsWith("/api/access/")&&!path.equals("/api/access/reauth")||path.equals("/api/workspace/backup")||path.equals("/api/workspace/restore")||path.startsWith("/api/workspace/operations/")||path.endsWith("/sharing")||path.endsWith("/reopen"));
                if(sensitive&&!recent(request)){deny(response,403,"Confirm your password in Household access before this sensitive change");return;}
                AccessContext.enter(actor);
            }
            chain.doFilter(request, response);
        } finally { if(previousActor==null)AccessContext.clear();else AccessContext.enter(previousActor);guard.unlock(); }
    }
    private boolean allowedOrigin(String origin, HttpServletRequest request) {
        try {
            URI uri = URI.create(origin);
            // Only loopback origins, never wildcard, forwarded Host, or arbitrary network exposure.
            if (!Set.of("localhost", "127.0.0.1", "[::1]", "::1").contains(uri.getHost())) return false;
            String own = request.getScheme() + "://" + request.getHeader("Host");
            return origin.equals(own) || origins.contains(origin);
        } catch (Exception e) { return false; }
    }
    private void deny(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status); response.setContentType("text/plain;charset=UTF-8"); response.getWriter().write(message);
    }
}
