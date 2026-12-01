package ledgerline.mutation;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.info.InfoContributor;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.IterableConfigurationPropertySource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Binds {@code ledgerline.mutation.*} only under the {@code mutation} profile. Without it, any such
 * property or environment variable stops startup, so a stray setting can never weaken a normal run.
 * Under the profile, an unknown switch name also stops startup instead of being silently ignored.
 */
@Configuration(proxyBeanMethods = false)
public class MutationConfiguration {

    static final String PREFIX = "ledgerline.mutation";
    static final String PROFILE = "mutation";

    private static final ConfigurationPropertyName PREFIX_NAME = ConfigurationPropertyName.of(PREFIX);
    /** Switch names with separators removed, so skip-idempotency and SKIP_IDEMPOTENCY compare equal. */
    private static final Set<String> KNOWN = Set.of("skipidempotency", "skipinbox", "commitoffsetfirst");

    private static final Logger LOG = LoggerFactory.getLogger(MutationConfiguration.class);

    @Bean
    MutationSwitches mutationSwitches(Environment environment) {
        List<String> names = namesUnderPrefix(environment);
        if (!environment.matchesProfiles(PROFILE)) {
            if (!names.isEmpty()) {
                throw new IllegalStateException(
                        PREFIX + ".* is set but the '" + PROFILE + "' profile is not active; refusing to start");
            }
            return MutationSwitches.NONE;
        }
        List<String> unknown = names.stream().filter(n -> !KNOWN.contains(normalise(n))).toList();
        if (!unknown.isEmpty()) {
            throw new IllegalStateException("Unknown mutation switch " + unknown + " under " + PREFIX);
        }
        MutationSwitches switches = Binder.get(environment)
                .bind(PREFIX, Bindable.of(MutationSwitches.class))
                .orElse(MutationSwitches.NONE);
        switches.active().forEach(name -> LOG.warn("Mutation switch active: {}.{}", PREFIX, name));
        return switches;
    }

    @Bean
    InfoContributor mutationInfo(MutationSwitches switches) {
        return builder -> builder.withDetail("mutations", switches.active());
    }

    /** Every name under the prefix in every source, so environment variables count as well as properties. */
    private static List<String> namesUnderPrefix(Environment environment) {
        Iterable<?> sources = ConfigurationPropertySources.get(environment);
        Stream.Builder<String> names = Stream.builder();
        for (Object source : sources) {
            if (source instanceof IterableConfigurationPropertySource iterable) {
                iterable.stream()
                        .filter(PREFIX_NAME::isAncestorOf)
                        .map(name -> name.toString().substring(PREFIX.length() + 1))
                        .forEach(names::add);
            }
        }
        return names.build().distinct().toList();
    }

    private static String normalise(String name) {
        return name.replaceAll("[^A-Za-z0-9]", "").toLowerCase(Locale.ROOT);
    }
}
