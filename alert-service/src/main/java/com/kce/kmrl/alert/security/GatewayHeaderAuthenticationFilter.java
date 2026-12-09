package com.kce.kmrl.alert.security;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
@Component
public class GatewayHeaderAuthenticationFilter extends OncePerRequestFilter {
 private static final Set<String> ROLES=Set.of("OC","MDS","SADA","SYSTEM","ADMIN");
 private final String secret;
 public GatewayHeaderAuthenticationFilter(@Value("${alert.security.gateway-secret}") String secret){if(secret==null||secret.isBlank())throw new IllegalStateException("alert.security.gateway-secret must be configured.");this.secret=secret;}
 protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain)throws ServletException,IOException{
  String path=req.getRequestURI();if(path.equals("/actuator/health")||path.equals("/actuator/info")){chain.doFilter(req,res);return;}
  String presented=req.getHeader("X-Gateway-Secret");
  if(presented==null||!MessageDigest.isEqual(secret.getBytes(StandardCharsets.UTF_8),presented.getBytes(StandardCharsets.UTF_8))){reject(res,"Missing or incorrect gateway secret");return;}
  String id=req.getHeader("X-User-Id"),role=req.getHeader("X-User-Role");
  if(id==null||id.isBlank()||role==null||role.isBlank()){reject(res,"Missing gateway caller identity");return;}
  String clean=role.trim().toUpperCase(Locale.ROOT).replaceFirst("^ROLE_","");
  if(!ROLES.contains(clean)){reject(res,"Unrecognized caller role");return;}
  SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(id.trim(),null,Set.of(new SimpleGrantedAuthority("ROLE_"+clean))));
  chain.doFilter(req,res);
 }
 private void reject(HttpServletResponse res,String message)throws IOException{res.setStatus(401);res.setContentType("application/json");res.getWriter().write("{\"status\":401,\"error\":\"Unauthorized\",\"message\":\""+message+"\"}");}
}