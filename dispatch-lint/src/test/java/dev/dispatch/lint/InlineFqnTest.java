package dev.dispatch.lint;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("The inline-fqn rule")
class InlineFqnTest {
    @TempDir
    Path root;

    @Test
    @DisplayName("reports each type written through its package, with the import to add")
    void reportsInlineQualifiedTypes() {
        assertThat(Fixture.compile(root, "Bad.java", """
                class Bad {
                    java.time.Instant started = java.time.Instant.now();
                    java.util.Map.Entry<String, String> entry;
                }
                """)).containsExactly(
                "2:14: [inline-fqn] java.time.Instant is written inline. Add `import java.time.Instant;`"
                        + " and use the simple name (AGENTS.md, Engine code).",
                "2:42: [inline-fqn] java.time.Instant is written inline. Add `import java.time.Instant;`"
                        + " and use the simple name (AGENTS.md, Engine code).",
                "3:14: [inline-fqn] java.util.Map is written inline. Add `import java.util.Map;`"
                        + " and use the simple name (AGENTS.md, Engine code).");
    }

    @Test
    @DisplayName("accepts imported types, and the qualified types javac infers for var and lambdas")
    void acceptsImportedAndInferredTypes() {
        assertThat(Fixture.compile(root, "Good.java", """
                import java.time.Instant;
                import java.util.List;
                import java.util.Map;
                import java.util.function.Function;

                class Good {
                    String text = "No enum constant java.time.Instant.NOW";
                    Map.Entry<String, Instant> entry;

                    int inferred() {
                        var now = Instant.now();
                        Function<List<Instant>, Integer> size = times -> times.size();
                        return size.apply(List.of(now));
                    }
                }
                """)).isEmpty();
    }

    @Test
    @DisplayName("checks the anonymous class body but ignores its generated constructor parameters")
    void anonymousConstructor() {
        assertThat(Fixture.compile(root, "Anonymous.java", """
                class Anonymous {
                    Exception failure = new Exception("unavailable") {
                        java.lang.String detail;
                    };
                }
                """)).containsExactly(
                "3:18: [inline-fqn] java.lang.String is written inline. Add `import java.lang.String;`"
                        + " and use the simple name (AGENTS.md, Engine code).");
    }

    @Test
    @DisplayName("reports in every top-level type of a file")
    void reportsInEveryTopLevelType() {
        assertThat(Fixture.compile(root, "First.java", """
                class First {
                    java.time.Instant one;
                }

                class Second {
                    java.time.Duration two;
                }
                """)).extracting(error -> error.substring(0, error.indexOf(" is written")))
                .containsExactly("2:14: [inline-fqn] java.time.Instant", "6:14: [inline-fqn] java.time.Duration");
    }

    @Test
    @DisplayName("accepts a qualified type whose simple name already means another type in the file")
    void acceptsATypeAnImportCannotName() {
        assertThat(Fixture.compile(root, "Clash.java", """
                import java.util.Date;

                class Clash {
                    Date imported;
                    java.sql.Date qualified;
                    java.util.List<String> besideANestedType;

                    interface List {}
                }
                """)).isEmpty();
    }

    @Test
    @DisplayName("accepts a qualified type whose simple name means a type of the same package")
    void acceptsATypeASamePackageTypeHides() {
        Fixture.write(root, "app/Instant.java", "package app; class Instant {}");
        Fixture.write(root, "app/Uses.java", """
                package app;

                class Uses {
                    Instant own;
                    java.time.Instant qualified = java.time.Instant.now();
                }
                """);

        assertThat(Fixture.compile(root)).isEmpty();
    }

    @Test
    @DisplayName("accepts a qualified type whose simple name means an inherited nested type")
    void acceptsATypeAnInheritedNestedTypeHides() {
        Fixture.write(root, "Base.java", "class Base { static class Duration {} }");
        Fixture.write(root, "Derived.java", """
                class Derived extends Base {
                    Duration own;

                    java.time.Duration qualified() {
                        return java.time.Duration.ZERO;
                    }
                }
                """);

        assertThat(Fixture.compile(root)).isEmpty();
    }

    @Test
    @DisplayName("accepts a qualified type whose simple name means a type parameter or an on-demand import")
    void acceptsATypeATypeParameterOrOnDemandImportHides() {
        assertThat(Fixture.compile(root, "Hidden.java", """
                import java.awt.*;

                class Hidden {
                    List awt;
                    java.util.List<String> qualified;

                    <Instant> Instant generic(Instant given, java.time.Instant qualified) {
                        return given;
                    }
                }
                """)).isEmpty();
    }

    @Test
    @DisplayName("reports a qualified type whose simple name means a type only somewhere else in the file")
    void reportsWhereTheSimpleNameIsFree() {
        assertThat(Fixture.compile(root, "Scoped.java", """
                class Scoped {
                    java.time.Instant free;
                    java.lang.String sameType;

                    static class Inner {
                        java.time.Instant hidden;

                        class Instant {}
                    }

                    void local() {
                        java.time.Duration before;
                        class Duration {}
                        java.time.Duration after;
                    }
                }
                """)).extracting(error -> error.substring(0, error.indexOf(" is written")))
                .containsExactly(
                        "2:14: [inline-fqn] java.time.Instant",
                        "3:14: [inline-fqn] java.lang.String",
                        "12:18: [inline-fqn] java.time.Duration");
    }

    @Test
    @DisplayName("checks package-info.java and module-info.java, and the types beside them")
    void checksPackageAndModuleDeclarations() {
        Fixture.write(root, "module-info.java", """
                /** A module. */
                module app {
                    exports app.api;
                    uses java.util.function.Supplier;
                }
                """);
        Fixture.write(root, "app/api/package-info.java", """
                /** A package. */
                @java.lang.Deprecated
                package app.api;
                """);
        Fixture.write(root, "app/api/Planted.java", """
                package app.api;

                public class Planted {
                    java.time.Instant inline;
                }
                """);

        assertThat(Fixture.compile(root)).extracting(error -> error.substring(0, error.indexOf(" is written")))
                .containsExactlyInAnyOrder(
                        "module-info.java 4:28: [inline-fqn] java.util.function.Supplier",
                        "package-info.java 2:11: [inline-fqn] java.lang.Deprecated",
                        "Planted.java 4:14: [inline-fqn] java.time.Instant");
    }
}
