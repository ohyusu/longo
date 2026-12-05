package io.github.ohyusu.longo.code.workspace;

import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import static org.assertj.core.api.Assertions.assertThat;

class WorkspaceGlobTest {
    @ParameterizedTest
    @MethodSource("patterns")
    void matchesTheDefinedGlobLanguage(String glob, String path, boolean expected) {
        assertThat(WorkspaceGlob.compile(glob).matcher(path).matches())
                .as("glob <%s> against <%s>", glob, path).isEqualTo(expected);
    }

    static Stream<Arguments> patterns() {
        return Stream.of(
                Arguments.of("*", "a.txt", true),
                Arguments.of("*", "dir/a.txt", false),
                Arguments.of("?", "😀", true),
                Arguments.of("?", "/", false),
                Arguments.of("?", "ab", false),
                Arguments.of("**", "dir/a\nb.txt", true),
                Arguments.of("a**b", "a/dir/\nb", true),
                Arguments.of("a*b", "a/dir/b", false),
                Arguments.of("**/file", "dir/file", true),
                Arguments.of("**/file", "file", false),
                Arguments.of("src/**/file", "src/dir/file", true),
                Arguments.of("src/**/file", "src/file", false),
                Arguments.of("*.{java,kt}", "App.kt", true),
                Arguments.of("*.{java,kt}", "App.txt", false),
                Arguments.of("{,a}b", "b", true),
                Arguments.of("{,a}b", "ab", true),
                Arguments.of("{a,}", "", true),
                Arguments.of("{a,b}{c,d}", "bd", true),
                Arguments.of("a,b}", "a,b}", true),
                Arguments.of("a.(x)+$^|b", "a.(x)+$^|b", true),
                Arguments.of("a.(x)+$^|b", "axxb", false),
                Arguments.of("x{2}", "x2", true),
                Arguments.of("x{2}", "xx", false),
                Arguments.of("x\\{2\\}", "x{2}", true),
                Arguments.of("a\\*", "a*", true),
                Arguments.of("a\\?", "ab", false),
                Arguments.of("a\\\\b", "a\\b", true),
                Arguments.of("[a-zA-Z0-9_]", "_", true),
                Arguments.of("[a-zA-Z0-9_]", "/", false),
                Arguments.of("[!a-z]", "Z", true),
                Arguments.of("[!a-z]", "a", false),
                Arguments.of("[!a-z]", "/", false),
                Arguments.of("[^a]", "^", true),
                Arguments.of("[^a]", "b", false),
                Arguments.of("[-a]", "-", true),
                Arguments.of("[a-]", "-", true),
                Arguments.of("[[]", "[", true),
                Arguments.of("[\\]", "\\", true),
                Arguments.of("[&&]", "&", true),
                Arguments.of("[.-0]", ".", true),
                Arguments.of("[.-0]", "0", true),
                Arguments.of("[.-0]", "/", false),
                Arguments.of("[!.-0]", "/", false),
                Arguments.of("[!.-0]", "1", true),
                Arguments.of("[😀-😃]", "😁", true),
                Arguments.of("[😀-😃]", "😄", false),
                Arguments.of("É", "é", false),
                Arguments.of("é", "é", true),
                Arguments.of("é", "e\u0301", false));
    }
}
