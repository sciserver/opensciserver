package org.sciserver.testservice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.stream.Collectors;
import org.sciserver.racm.client.RACMClient;
import org.sciserver.racm.ugm.model.GroupInfo;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Existing-service adapter; never returns upstream bodies in errors. */
@Component
public class ToyDataApi {
    private final Settings settings;
    private final AccountProvider accounts;
    private final ObjectMapper mapper;
    private final RACMClient racm;
    private final RemoteHttp http = new RemoteHttp(HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build());

    /** Share existing ownership, authorization and bounded API adapters. */
    public ToyDataApi(Settings settings, AccountProvider accounts, ObjectMapper mapper) {
        this.settings = settings;
        this.accounts = accounts;
        this.mapper = mapper;
        this.racm = new ServiceRacmClient(settings.racmUrl + "/");
    }

    String session(JsonNode user) {
        return accounts.login(user.path("username").asText(), user.path("password").asText());
    }

    void logout(String token) {
        try {
            RemoteHttp.Reply result = http.call(URI.create(settings.baseUrl + "/login-portal/logout"),
                    "GET", "Cookie", "portalCookie=" + token, null);
            if (result.status != 302) {
                throw new IllegalStateException();
            }
        } catch (Exception exception) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Toy probe session cleanup failed");
        }
    }

    void register(JsonNode user) {
        String username = user.path("username").asText();
        String password = user.path("password").asText();
        String form = Map.of("username", username, "email", username + "@example.com",
                "password", password, "confirmPassword", password).entrySet().stream()
                .map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        try {
            RemoteHttp.Reply response = http.call(URI.create(settings.baseUrl + "/login-portal/register"),
                    "POST", null, null, form, "application/x-www-form-urlencoded");
            if (response.status != 302) {
                throw new IllegalStateException();
            }
        } catch (Exception exception) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "Toy account registration failed; inspect before retry");
        }
    }

    JsonNode racm(String token, String method, String path, JsonNode body) {
        try {
            if ("GET".equals(method) && "/user".equals(path)) {
                return mapper.valueToTree(racm.getUser(token));
            }
            if ("GET".equals(method) && "/mygroups".equals(path)) {
                return mapper.valueToTree(racm.getUserGroups(token));
            }
            if ("POST".equals(method) && "/groups".equals(path)) {
                return mapper.valueToTree(racm.manageGroup(mapper.treeToValue(body, GroupInfo.class), token));
            }
            // Acceptance and deletion are not exposed by the existing shared client.
            RemoteHttp.Reply response = http.call(URI.create(settings.racmUrl + "/ugm/rest" + path),
                    method, "X-Auth-Token", token, body == null ? null : mapper.writeValueAsString(body));
            if (response.status == 404 && "GET".equals(method)) {
                return mapper.missingNode();
            }
            if (response.status != 200 && response.status != 204) {
                throw new IllegalStateException();
            }
            return response.body.isBlank() ? mapper.nullNode() : mapper.readTree(response.body);
        } catch (Exception exception) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "Toy group operation failed; state retained for retry");
        }
    }
}
