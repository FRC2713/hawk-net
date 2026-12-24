// Minimal JSON reader for the conformance vectors. Test-only: aborts on malformed input.
#pragma once

#include <cstdint>
#include <cstdlib>
#include <fstream>
#include <iostream>
#include <iterator>
#include <string>
#include <utility>
#include <vector>

namespace json {

class Value {
public:
    enum class Type { Null, Bool, Number, String, Array, Object };

    Type type = Type::Null;
    int64_t number = 0;  // the vectors only use integers; also 0/1 for booleans
    std::string string;
    std::vector<Value> array;
    std::vector<std::pair<std::string, Value>> object;

    bool is_null() const { return type == Type::Null; }

    const Value& operator[](const std::string& key) const {
        for (const auto& [k, v] : object) {
            if (k == key) return v;
        }
        std::cerr << "missing JSON key: " << key << "\n";
        std::abort();
    }

    std::vector<std::string> strings() const {
        std::vector<std::string> out;
        for (const auto& v : array) out.push_back(v.string);
        return out;
    }
};

class Parser {
public:
    explicit Parser(std::string text) : text_(std::move(text)) {}

    Value parse() {
        Value v = value();
        skip_space();
        if (pos_ != text_.size()) fail("trailing characters");
        return v;
    }

private:
    [[noreturn]] void fail(const char* why) const {
        std::cerr << "bad JSON at byte " << pos_ << ": " << why << "\n";
        std::abort();
    }

    void skip_space() {
        while (pos_ < text_.size() && (text_[pos_] == ' ' || text_[pos_] == '\n' || text_[pos_] == '\r' || text_[pos_] == '\t')) ++pos_;
    }

    char peek() {
        skip_space();
        if (pos_ >= text_.size()) fail("unexpected end");
        return text_[pos_];
    }

    bool take(char c) {
        if (peek() != c) return false;
        ++pos_;
        return true;
    }

    void expect(char c) {
        if (!take(c)) fail("unexpected character");
    }

    void literal(const std::string& word) {
        if (text_.compare(pos_, word.size(), word) != 0) fail("unknown literal");
        pos_ += word.size();
    }

    std::string quoted() {
        expect('"');
        std::string out;
        while (pos_ < text_.size() && text_[pos_] != '"') {
            if (text_[pos_] == '\\') {
                ++pos_;
                if (pos_ >= text_.size() || (text_[pos_] != '"' && text_[pos_] != '\\' && text_[pos_] != '/')) {
                    fail("unsupported escape");
                }
            }
            out.push_back(text_[pos_++]);
        }
        expect('"');
        return out;
    }

    Value value() {
        Value v;
        switch (peek()) {
            case '{':
                v.type = Value::Type::Object;
                ++pos_;
                if (take('}')) return v;
                do {
                    std::string key = quoted();
                    expect(':');
                    v.object.emplace_back(std::move(key), value());
                } while (take(','));
                expect('}');
                return v;
            case '[':
                v.type = Value::Type::Array;
                ++pos_;
                if (take(']')) return v;
                do {
                    v.array.push_back(value());
                } while (take(','));
                expect(']');
                return v;
            case '"':
                v.type = Value::Type::String;
                v.string = quoted();
                return v;
            case 'n':
                literal("null");
                return v;
            case 't':
                literal("true");
                v.type = Value::Type::Bool;
                v.number = 1;
                return v;
            case 'f':
                literal("false");
                v.type = Value::Type::Bool;
                return v;
            default: {
                size_t end = pos_;
                if (text_[end] == '-') ++end;
                size_t digits = end;
                while (end < text_.size() && text_[end] >= '0' && text_[end] <= '9') ++end;
                if (end == digits) fail("expected a value");
                v.type = Value::Type::Number;
                v.number = std::stoll(text_.substr(pos_, end - pos_));
                pos_ = end;
                return v;
            }
        }
    }

    std::string text_;
    size_t pos_ = 0;
};

inline Value load(const std::string& path) {
    std::ifstream in(path, std::ios::binary);
    if (!in) {
        std::cerr << "cannot open " << path << "\n";
        std::abort();
    }
    return Parser(std::string(std::istreambuf_iterator<char>(in), {})).parse();
}

}  // namespace json
