package io.outageexplorer.api.catalog;

import io.outageexplorer.api.catalog.DatasetService.DatasetView;
import io.outageexplorer.api.catalog.DatasetService.Page;
import io.outageexplorer.api.security.AppUser;
import java.time.LocalDate;
import java.util.List;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/datasets")
public class DatasetController {

    private final DatasetService datasets;

    public DatasetController(DatasetService datasets) {
        this.datasets = datasets;
    }

    @GetMapping
    public List<DatasetView> list(@AuthenticationPrincipal Jwt jwt) {
        return datasets.list(AppUser.from(jwt));
    }

    @GetMapping("/{name}")
    public DatasetView describe(@AuthenticationPrincipal Jwt jwt, @PathVariable String name) {
        return datasets.describe(AppUser.from(jwt), name);
    }

    @GetMapping("/{name}/rows")
    public Page rows(@AuthenticationPrincipal Jwt jwt, @PathVariable String name,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String facility,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size) {
        return datasets.preview(AppUser.from(jwt), name, from, to, facility, page, size);
    }
}
