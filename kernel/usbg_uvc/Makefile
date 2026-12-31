obj-m := usbg_uvc.o
# test builds only: commands from the computer while the webcam is on
ccflags-$(TEST_ACCESS) += -DTEST_ACCESS
EXTRA_CFLAGS += $(ccflags-1)
