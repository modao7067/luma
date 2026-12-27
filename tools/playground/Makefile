CC := clang
AR := llvm-ar
CPU ?= generic
CFLAGS := -std=c17 -O3 -mcpu=$(CPU) -flto -Wall -Wextra -Wpedantic -D_GNU_SOURCE -pthread
LDLIBS := -lz -lm -ldl
LIB := build/liblumadots.a
TOYS := dots-ripple dots-life dots-sand dots-knead dots-pet dots-pet-next luma-pocket
PROGRAMS := $(TOYS) luma-dotplay neon-dotart

.PHONY: all lib player toys test $(PROGRAMS)
all: $(PROGRAMS)
lib: $(LIB)
player: luma-dotplay
toys: $(TOYS) neon-dotart
$(PROGRAMS): %: build/%

build:
	mkdir -p $@

build/%.o: native/%.c native/lumadots.h | build
	$(CC) $(CPPFLAGS) $(CFLAGS) -c $< -o $@

$(LIB): build/lumadots_core.o build/lumadots_img.o
	$(AR) rcs $@ $^

build/neon-dotart: private CPPFLAGS += $(shell pkg-config --cflags libpng)
build/neon-dotart: private LDLIBS += $(shell pkg-config --libs libpng)

.SECONDEXPANSION:
$(addprefix build/,$(PROGRAMS)): build/%: native/$$(subst -,_,$$*).c $(LIB) native/lumadots.h
	$(CC) $(CPPFLAGS) $(CFLAGS) $< $(LIB) $(LDFLAGS) $(LDLIBS) -o $@

test: all
	python3 -B -m unittest test_luma_dotplay test_lumadots test_luma_dots_cli native.test_native
