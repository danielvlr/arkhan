package io.outageexplorer.api.catalog;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * The closed list of datasets the product exposes. If a name is not here, no endpoint will
 * read it: the catalog is the allowlist that the SQL path checks table references against.
 */
@Component
public class Catalog {

    private final Map<String, DatasetDef> byName = new LinkedHashMap<>();

    public Catalog(ObjectMapper json) {
        try (InputStream in = Catalog.class.getResourceAsStream("/catalog.json")) {
            List<DatasetDef> defs = json.readValue(in, new TypeReference<>() {});
            for (DatasetDef def : defs) {
                if (def.sensitivity() == null) {
                    // An unclassified dataset must not default to visible.
                    throw new IllegalStateException("Dataset " + def.name() + " has no sensitivity in catalog.json");
                }
                // Names are interpolated into SQL as identifiers, so they must be plain ones.
                if (!def.name().matches("[a-z_][a-z0-9_]*")) {
                    throw new IllegalStateException("Dataset name '" + def.name() + "' is not a plain identifier");
                }
                byName.put(def.name().toLowerCase(Locale.ROOT), def);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public Collection<DatasetDef> all() {
        return byName.values();
    }

    /** Case-insensitive, like SQL identifiers. */
    public Optional<DatasetDef> find(String name) {
        return name == null ? Optional.empty() : Optional.ofNullable(byName.get(name.toLowerCase(Locale.ROOT)));
    }
}
