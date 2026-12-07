package io.outageexplorer.api.query;

import io.outageexplorer.api.query.QueryService.QueryResult;
import io.outageexplorer.api.security.AppUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/query")
public class QueryController {

    public record QueryRequest(@NotBlank String sql) {}

    private final QueryService queries;

    public QueryController(QueryService queries) {
        this.queries = queries;
    }

    @PostMapping
    public QueryResult run(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody QueryRequest request) {
        return queries.run(AppUser.from(jwt), request.sql());
    }
}
