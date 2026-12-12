package tcm.catalog;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

/** 依常用字表帶出藥名注音（不含聲調，音節間以空白分隔）。查不到的字交由人工填寫。 */
@Service
public class ZhuyinService {

    public record Result(String key, List<String> missing) {}

    private final Map<Integer, String> chars = new HashMap<>();
    private final Map<String, String> words = new LinkedHashMap<>();

    ZhuyinService() {
        try (var in = new BufferedReader(new InputStreamReader(
                new ClassPathResource("zhuyin.txt").getInputStream(), StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                line = line.strip();
                if (line.isEmpty() || line.startsWith("#")) continue;
                if (line.startsWith("=")) {
                    int space = line.indexOf(' ');
                    words.put(line.substring(1, space), line.substring(space + 1));
                } else {
                    String[] part = line.split(" ", 2);
                    part[1].codePoints().forEach(c -> {
                        if (chars.put(c, part[0]) != null) {
                            throw new IllegalStateException("注音表重複的字：" + Character.toString(c));
                        }
                    });
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 有任何漢字查不到時 key 為 null。 */
    public Result lookup(String name) {
        List<String> syllables = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (int i = 0; i < name.length(); ) {
            int at = i;
            var word = words.entrySet().stream().filter(e -> name.startsWith(e.getKey(), at)).findFirst();
            if (word.isPresent()) {
                syllables.add(word.get().getValue());
                i += word.get().getKey().length();
                continue;
            }
            int c = name.codePointAt(i);
            i += Character.charCount(c);
            if (Character.UnicodeScript.of(c) != Character.UnicodeScript.HAN) continue;
            String zhuyin = chars.get(c);
            if (zhuyin == null) missing.add(Character.toString(c));
            else syllables.add(zhuyin);
        }
        boolean complete = missing.isEmpty() && !syllables.isEmpty();
        return new Result(complete ? String.join(" ", syllables) : null, missing);
    }
}
