/* SPDX-License-Identifier: LGPL-2.1-or-later */
// Uses the host Rime Lua VM. No extra VM, subprocess, DNS or external connection.
#include <arpa/inet.h>
#include <fcntl.h>
#include <poll.h>
#include <sys/socket.h>
#include <unistd.h>
#include <algorithm>
#include <chrono>
#include <cstdlib>
#include <cerrno>
#include <string>

extern "C" {
struct lua_State;
const char *lua_tolstring(lua_State *, int, size_t *);
const char *lua_pushlstring(lua_State *, const char *, size_t);
}

extern "C" __attribute__((visibility("default"))) int qiwo_loopback(lua_State *state) {
    std::string args[5];
    for (int i = 0; i < 5; ++i) {
        size_t n = 0;
        const char *p = lua_tolstring(state, i + 1, &n);
        if (!p || n == 0 || n > 256) return 0;
        args[i].assign(p, n);
    }
    auto digits = [](const std::string &s) { return s.find_first_not_of("0123456789") == std::string::npos; };
    if (!digits(args[0]) || !digits(args[4]) || args[0].size() > 5 || args[4].size() > 5 ||
        args[1].size() != 64 || args[1].find_first_not_of("0123456789abcdefABCDEF") != std::string::npos ||
        (args[2] != "rewrite" && args[2] != "async_query") ||
        args[3].find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789 '`-") != std::string::npos) return 0;
    int port = std::atoi(args[0].c_str());
    if (port < 1 || port > 65535) return 0;
    int ms = args[2] == "async_query" ? 25 : std::max(500, std::min(1500, std::atoi(args[4].c_str())));
    auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(ms);
    int fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return 0;
    struct Owner { int fd; ~Owner() { close(fd); } } owner{fd};
    if (fcntl(fd, F_SETFL, O_NONBLOCK) < 0) return 0;
    auto retryable = [] { return errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK; };
    auto wait = [&](short events) {
        for (;;) {
            auto remaining = std::chrono::duration_cast<std::chrono::milliseconds>(deadline - std::chrono::steady_clock::now()).count();
            if (remaining <= 0) return false;
            pollfd p{fd, events, 0};
            int result = poll(&p, 1, static_cast<int>(remaining));
            if (result < 0 && retryable()) continue;
            return result > 0 && (p.revents & events);
        }
    };
    sockaddr_in address{};
    address.sin_family = AF_INET; address.sin_port = htons(port); address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (connect(fd, reinterpret_cast<sockaddr *>(&address), sizeof(address)) != 0) {
        if (!wait(POLLOUT)) return 0;
        int error = 0; socklen_t size = sizeof(error);
        if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &error, &size) != 0 || error) return 0;
    }
    std::string body = "{\"input\":\"" + args[3] + "\"}";
    // Lua supplies a compact JSON object with escaped preedit and candidates.
    size_t length = 0;
    const char *context = lua_tolstring(state, 6, &length);
    if (context && length > 2 && length <= 32768 && context[0] == '{' && context[length - 1] == '}') {
        body.back() = ',';
        body.append(context + 1, length - 1);
    }
    std::string request = "POST /v1/" + args[2] + " HTTP/1.1\r\nHost: 127.0.0.1:" + args[0] +
        "\r\nX-Qiwo-Token: " + args[1] + "\r\nContent-Type: application/json\r\nContent-Length: " +
        std::to_string(body.size()) + "\r\nConnection: close\r\n\r\n" + body;
    size_t sent = 0;
    while (sent < request.size()) {
        if (!wait(POLLOUT)) return 0;
        auto n = send(fd, request.data() + sent, request.size() - sent, MSG_NOSIGNAL);
        if (n < 0 && retryable()) continue;
        if (n <= 0) return 0;
        sent += n;
    }
    std::string reply;
    char buffer[2048];
    while (true) {
        if (!wait(POLLIN)) return 0;
        auto n = recv(fd, buffer, sizeof(buffer), 0);
        if (n < 0 && retryable()) continue;
        if (n == 0) break;
        if (n < 0 || reply.size() + n > 16384) return 0;
        reply.append(buffer, n);
    }
    if (reply.rfind("HTTP/1.1 200 ", 0) != 0 && reply.rfind("HTTP/1.0 200 ", 0) != 0) return 0;
    auto pos = reply.find("\r\n\r\n");
    if (pos == std::string::npos) return 0;
    pos += 4;
    lua_pushlstring(state, reply.data() + pos, reply.size() - pos);
    return 1;
}
