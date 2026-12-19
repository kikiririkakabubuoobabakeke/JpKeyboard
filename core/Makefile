# Standalone Makefile for building the pure C++17 Looped KKC CPU engine on Linux/macOS
# Usage:
#   make -C core -j4 all
#   make -C core ARCH_FLAGS="-mavx2 -mfma -mf16c" all   # portable x86_64 AVX2 build

CXX ?= g++
ARCH_FLAGS ?= -march=native
CXXFLAGS := -std=c++17 -O3 $(ARCH_FLAGS) -Wall -Wextra -Wno-unused-parameter -pthread -Iinclude -Isrc
LDFLAGS := -pthread

BUILD_DIR := build-linux

CORE_SRCS := src/kkc_loop_kernels.cpp src/kkc_loop_engine.cpp src/jpconv_loop_adapter.cpp
CORE_OBJS := $(patsubst src/%.cpp,$(BUILD_DIR)/%.o,$(CORE_SRCS))

.PHONY: all clean test

all: $(BUILD_DIR)/kkc_loop_cli $(BUILD_DIR)/kkc_loop_test

$(BUILD_DIR):
	mkdir -p $(BUILD_DIR)

$(BUILD_DIR)/%.o: src/%.cpp include/kkc_loop.h include/jpconv_loop_adapter.h src/kkc_loop_format.h src/kkc_loop_kernels.h | $(BUILD_DIR)
	$(CXX) $(CXXFLAGS) -c $< -o $@

$(BUILD_DIR)/libkkc_loop.a: $(CORE_OBJS)
	ar rcs $@ $^

$(BUILD_DIR)/kkc_loop_cli: tools/kkc_loop_cli.cpp $(BUILD_DIR)/libkkc_loop.a
	$(CXX) $(CXXFLAGS) $< $(BUILD_DIR)/libkkc_loop.a -o $@ $(LDFLAGS)

$(BUILD_DIR)/kkc_loop_test: tests/kkc_loop_test.cpp $(BUILD_DIR)/libkkc_loop.a
	$(CXX) $(CXXFLAGS) $< $(BUILD_DIR)/libkkc_loop.a -o $@ $(LDFLAGS)

test: $(BUILD_DIR)/kkc_loop_test
	$(BUILD_DIR)/kkc_loop_test

clean:
	rm -rf $(BUILD_DIR)
