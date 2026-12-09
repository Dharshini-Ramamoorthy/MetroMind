package com.kce.kmrl.alert.security;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.*;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.*;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import java.util.Map;
@Configuration @EnableWebSecurity @EnableMethodSecurity
public class SecurityConfig {
 private final GatewayHeaderAuthenticationFilter filter; private final ObjectMapper mapper=new ObjectMapper();
 public SecurityConfig(GatewayHeaderAuthenticationFilter filter){this.filter=filter;}
 @Bean public SecurityFilterChain filterChain(HttpSecurity http)throws Exception{
  http.csrf(c->c.disable()).cors(c->c.disable()).sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
   .authorizeHttpRequests(a->a.requestMatchers("/actuator/health","/actuator/info").permitAll().anyRequest().authenticated())
   .addFilterBefore(filter,UsernamePasswordAuthenticationFilter.class)
   .exceptionHandling(e->e.authenticationEntryPoint((q,r,x)->{r.setStatus(401);r.setContentType(MediaType.APPLICATION_JSON_VALUE);mapper.writeValue(r.getWriter(),Map.of("status",401,"error","Unauthorized","message","Requests must go through api-gateway."));})
   .accessDeniedHandler((q,r,x)->{r.setStatus(403);r.setContentType(MediaType.APPLICATION_JSON_VALUE);mapper.writeValue(r.getWriter(),Map.of("status",403,"error","Forbidden","message","Your role does not have permission to perform this action."));}));
  return http.build();
 }
}