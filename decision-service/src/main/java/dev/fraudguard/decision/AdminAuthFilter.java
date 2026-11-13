package dev.fraudguard.decision;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Protege a API de regras: quem muda regra muda o que é aprovado. Token comparado em tempo
 * constante; toda escrita exige {@code X-Actor}, que vai para a trilha de ativações.
 */
@Component
public class AdminAuthFilter extends OncePerRequestFilter {

  private static final Pattern ACTOR = Pattern.compile("[A-Za-z0-9._@-]{1,64}");
  private final byte[] token;

  public AdminAuthFilter(FraudGuardProperties props) {
    this.token = props.admin().token().getBytes(StandardCharsets.UTF_8);
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest req) {
    String p = req.getRequestURI();
    return !(p.startsWith("/v1/rules") || p.startsWith("/v1/rule-sets"));
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest req, HttpServletResponse res, FilterChain chain)
      throws ServletException, IOException {
    if (token.length == 0) {
      res.sendError(404); // API desligada: sem token configurado, não existe
      return;
    }
    String auth = req.getHeader("Authorization");
    byte[] given =
        auth != null && auth.startsWith("Bearer ")
            ? auth.substring(7).getBytes(StandardCharsets.UTF_8)
            : new byte[0];
    if (!MessageDigest.isEqual(token, given)) {
      res.setHeader("WWW-Authenticate", "Bearer");
      res.sendError(401);
      return;
    }
    if (!"GET".equals(req.getMethod())) {
      String actor = req.getHeader("X-Actor");
      if (actor == null || !ACTOR.matcher(actor).matches()) {
        res.sendError(400, "X-Actor obrigatório em escritas ([A-Za-z0-9._@-]{1,64})");
        return;
      }
    }
    chain.doFilter(req, res);
  }
}
