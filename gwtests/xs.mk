#
# Repository-specific settings for gwtests/Makefile
#

HWMODULENAME=XSKernelSystolicAXI
BRIDGEBN=xs
TOPNAME=wrapper
SRCDIR = $(abspath ../generated/$(HWMODULENAME))

TARGETS = xs

.DEFAULT_GOAL := xs

SCALA_SRCS := $(shell find ../src -name '*.scala') ../build.sbt
GENCMD = (cd ../ ; sbt "runMain xs.$(HWMODULENAME)")
