package name.remal.gradle_plugins.sonarlint.internal.server;

import static com.google.common.base.Predicates.alwaysFalse;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static java.util.Map.Entry;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toUnmodifiableList;
import static name.remal.gradle_plugins.sonarlint.internal.SonarLintLanguageIncludes.getLanguageRelativePathPredicate;
import static name.remal.gradle_plugins.sonarlint.internal.server.SimpleProgressMonitor.SIMPLE_PROGRESS_MONITOR;
import static name.remal.gradle_plugins.sonarlint.internal.server.SonarLintSharedCode.withThreadLogger;
import static name.remal.gradle_plugins.toolkit.ObjectUtils.isNotEmpty;

import com.google.common.annotations.VisibleForTesting;
import java.rmi.RemoteException;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import name.remal.gradle_plugins.sonarlint.SonarLintLanguage;
import name.remal.gradle_plugins.sonarlint.SonarLintLanguageType;
import name.remal.gradle_plugins.sonarlint.internal.SourceFile;
import name.remal.gradle_plugins.sonarlint.internal.server.api.SonarLintAnalyzeParams;
import name.remal.gradle_plugins.sonarlint.internal.server.api.SonarLintAnalyzer;
import name.remal.gradle_plugins.sonarlint.internal.server.api.SonarLintLogSink;
import name.remal.gradle_plugins.toolkit.ObjectUtils;
import name.remal.gradle_plugins.toolkit.issues.Issue;
import org.jetbrains.annotations.Unmodifiable;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.sonar.api.batch.rule.ActiveRule;
import org.sonar.api.rule.RuleKey;
import org.sonar.api.server.rule.RulesDefinition.Rule;
import org.sonarsource.sonarlint.core.analysis.api.AnalysisConfiguration;
import org.sonarsource.sonarlint.core.analysis.api.ClientInputFile;
import org.sonarsource.sonarlint.core.analysis.container.module.ModuleContainer;
import org.sonarsource.sonarlint.core.commons.log.SonarLintLogger;
import org.sonarsource.sonarlint.core.commons.tracing.Trace;

@RequiredArgsConstructor
public class SonarLintAnalyzerDefault implements SonarLintAnalyzer {

    private static final Logger logger = LoggerFactory.getLogger(SonarLintAnalyzerDefault.class);


    private final SonarLintSharedCode shared;


    // SonarLint keeps child containers in SpringComponentContainer.children, a plain ArrayList.
    // Module container registration and unregistration both mutate that list, so concurrent
    // ModuleRegistry calls corrupt it. All ModuleRegistry mutations are serialized on this mutex.
    private final Object moduleRegistryMutex = new Object[0];

    @Override
    public Collection<Issue> analyze(
        SonarLintAnalyzeParams params,
        @Nullable SonarLintLogSink logSink
    ) throws RemoteException {
        logger.info(
            "Analyze requested for {} files (job ID: {}, module ID: {})",
            params.getSourceFiles().size(),
            params.getJobId(),
            params.getModuleId()
        );

        var repositoryRoot = params.getRepositoryRoot();
        var moduleId = params.getModuleId();
        var sourceFiles = params.getSourceFiles();
        var enabledLanguages = params.getEnabledLanguages();
        var sonarProperties = params.getSonarProperties();
        var enableRulesActivatedByDefault = params.isEnableRulesActivatedByDefault();
        var enabledRulesConfig = params.getEnabledRulesConfig();
        var disabledRulesConfig = params.getDisabledRulesConfig();
        var rulesPropertiesConfig = params.getRulesPropertiesConfig();

        if (sourceFiles.isEmpty()) {
            logger.info("No source files to analyze");
            return List.of();
        }

        if (enabledLanguages.isEmpty()
            || (!enableRulesActivatedByDefault && enabledRulesConfig.isEmpty())
        ) {
            logger.info("No languages or rules enabled for analysis");
            return List.of();
        }

        var activeRules = getActiveRules(
            enabledLanguages,
            enableRulesActivatedByDefault,
            enabledRulesConfig,
            disabledRulesConfig,
            rulesPropertiesConfig
        );
        if (activeRules.isEmpty()) {
            logger.info("No active rules found for analysis");
            return List.of();
        }

        LogMessageConsumer logMessageConsumer = logSink == null
            ? null
            : (level, message) -> logSink.onMessage(level.name(), message);
        return withThreadLogger(logMessageConsumer, () ->
            withSingleThreadedFirstFrontendScan(enabledLanguages, sourceFiles, sonarProperties, () -> {
                var inputFiles = sourceFiles.stream()
                    .map(SimpleClientInputFile::new)
                    .map(ClientInputFile.class::cast)
                    .collect(toUnmodifiableList());
                SonarLintLogger.get().debug("Start analyzing {} files in module '{}'", inputFiles.size(), moduleId);

                var analysisConfiguration = AnalysisConfiguration.builder()
                    .setBaseDir(repositoryRoot.toPath())
                    .addInputFiles(inputFiles)
                    .putAllExtraProperties(sonarProperties)
                    .addActiveRules(activeRules)
                    .build();

                Collection<Issue> issues = new LinkedHashSet<>();
                var issueConverter = new SonarIssueConverter(shared.getAllRules());
                Consumer<org.sonarsource.sonarlint.core.analysis.api.Issue> issueListener = sonarIssue -> {
                    synchronized (issues) {
                        var issue = issueConverter.convert(sonarIssue);
                        if (issue != null) {
                            issues.add(issue);
                        }
                    }
                };

                var moduleRegistry = shared.getAnalysisContainer().getModuleRegistry();
                var registryModuleId = moduleId + "#" + params.getJobId();

                try {
                    final ModuleContainer moduleContainer;
                    synchronized (moduleRegistryMutex) {
                        moduleContainer = requireNonNull(moduleRegistry.getContainerFor(registryModuleId));
                    }
                    var trace = Trace.begin(registryModuleId, "analyze");
                    try {
                        moduleContainer.analyze(
                            analysisConfiguration,
                            issueListener,
                            SIMPLE_PROGRESS_MONITOR,
                            trace
                        );
                        trace.finishSuccessfully();
                    } catch (Throwable e) {
                        trace.finishExceptionally(e);
                        throw e;
                    }

                } finally {
                    synchronized (moduleRegistryMutex) {
                        moduleRegistry.unregisterModule(registryModuleId);
                    }
                }

                return issues;
            })
        );
    }

    @Unmodifiable
    private Collection<ActiveRule> getActiveRules(
        Set<SonarLintLanguage> enabledLanguages,
        boolean enableRulesActivatedByDefault,
        Set<String> enabledRulesConfig,
        Set<String> disabledRulesConfig,
        Map<String, Map<String, String>> rulesPropertiesConfig
    ) {
        var enabledRules = getEnabledRules(
            enabledLanguages,
            enableRulesActivatedByDefault,
            enabledRulesConfig,
            disabledRulesConfig
        );

        var rulesProperties = getRuleProperties(rulesPropertiesConfig);
        return enabledRules.entrySet().stream()
            .map(entry -> {
                var ruleKey = entry.getKey();
                var rule = entry.getValue();

                var activeRule = ImmutableActiveRule.builder()
                    .ruleKey(ruleKey)
                    .language(rule.repository().language())
                    .severity(rule.severity())
                    .internalKey(rule.internalKey());

                var ruleProperties = rulesProperties.get(ruleKey);
                if (ruleProperties != null) {
                    activeRule.putAllParams(ruleProperties);
                }

                return activeRule.build();
            })
            .collect(toUnmodifiableList());
    }

    @Unmodifiable
    protected static Map<RuleKey, Map<String, String>> getRuleProperties(
        Map<String, Map<String, String>> rulePropertiesWithStringKeys
    ) {
        return rulePropertiesWithStringKeys.entrySet().stream()
            .filter(entry -> isNotEmpty(entry.getKey()) && isNotEmpty(entry.getValue()))
            .collect(toImmutableMap(
                entry -> RuleKey.parse(entry.getKey()),
                Entry::getValue,
                (oldProps, props) -> props
            ));
    }

    @Unmodifiable
    @VisibleForTesting
    Map<RuleKey, Rule> getEnabledRules(
        Set<SonarLintLanguage> enabledLanguages,
        boolean enableRulesActivatedByDefault,
        Set<String> enabledRulesConfig,
        Set<String> disabledRulesConfig
    ) {
        var enabledLanguageIds = enabledLanguages.stream()
            .map(SonarLintLanguageConverter::convertSonarLintLanguage)
            .flatMap(lang -> Stream.of(lang.name(), lang.getSonarLanguageKey()))
            .map(String::toLowerCase)
            .collect(toImmutableSet());

        var enabledRules = getRulesKeys(enabledRulesConfig);
        var disabledRules = getRulesKeys(disabledRulesConfig);

        return shared.getAllRules().entrySet().stream()
            .filter(entry -> {
                var ruleKey = entry.getKey();
                var rule = entry.getValue();

                var allRuleKeys = Stream.concat(
                    Stream.of(ruleKey),
                    rule.deprecatedRuleKeys().stream()
                ).collect(toImmutableSet());

                var ruleLanguage = rule.repository().language();
                if (!enabledLanguageIds.contains(ruleLanguage.toLowerCase())) {
                    return false;
                }

                if (disabledRules.stream().anyMatch(allRuleKeys::contains)) {
                    return false;
                }

                if (enableRulesActivatedByDefault && rule.activatedByDefault()) {
                    return true;
                }

                return enabledRules.stream().anyMatch(allRuleKeys::contains);
            })
            .collect(toImmutableMap(
                Entry::getKey,
                Entry::getValue,
                (oldRule, rule) -> rule
            ));
    }

    @Unmodifiable
    protected static Set<RuleKey> getRulesKeys(Collection<String> ruleKeyStrings) {
        return ruleKeyStrings.stream()
            .filter(ObjectUtils::isNotEmpty)
            .map(RuleKey::parse)
            .collect(toImmutableSet());
    }


    private final Object frontendScanMutex = new Object[0];

    @SneakyThrows
    private <T> T withSingleThreadedFirstFrontendScan(
        Set<SonarLintLanguage> enabledLanguages,
        Collection<SourceFile> sourceFiles,
        Map<String, String> sonarProperties,
        Callable<T> action
    ) {
        var enabledFrontendLanguages = enabledLanguages.stream()
            .filter(lang -> lang.getType() == SonarLintLanguageType.FRONTEND)
            .collect(toUnmodifiableList());
        if (enabledFrontendLanguages.isEmpty()) {
            return action.call();
        }

        Predicate<String> frontendRelativePathPredicate = alwaysFalse();
        for (var lang : enabledFrontendLanguages) {
            var langPredicate = getLanguageRelativePathPredicate(lang, sonarProperties);
            frontendRelativePathPredicate = frontendRelativePathPredicate.or(langPredicate);
        }
        var hasAnyFrontendSourceFile = sourceFiles.stream()
            .map(SourceFile::getRelativePath)
            .anyMatch(frontendRelativePathPredicate);
        if (hasAnyFrontendSourceFile) {
            synchronized (frontendScanMutex) {
                return action.call();
            }
        }

        return action.call();
    }

}
