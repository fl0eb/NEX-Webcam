@ Source of the machine code in app/assets/usbmode.txt (its first two lines). Not part of the build. To assemble it:
@ arm-none-eabi-gcc -c -x assembler-with-cpp -DMODE=4 -DCAVE=0xd9dc78 -DFUNC='"custom_key_USB"' usbmode.S && arm-none-eabi-objcopy -O binary usbmode.o usbmode.bin
@ Third USB mode for Sony's camera software (libObj.so, fw 1.03). Lives in the unused rest of the last code page.
@ The three places that read the USB setting call the small jump at 0x5a14f4, which is pointed here.
@ r0 = setting, r4 = the caller's object. MODE opens an app, everything else goes on as before.
	.syntax unified
	.arch armv6k
	.arm
	.text
	.globl start
start:
	lsl	r3, lr, #20
	lsr	r3, r3, #20
	ldr	r2, =0x23f		@ still/playback, hook at 0x59d23a
	cmp	r3, r2
	beq	still
	ldr	r2, =0x5a3		@ movie, hook at 0x5a559e
	cmp	r3, r2
	beq	movie
	ldr	r2, =0x8ff		@ start-up, hook at 0x5b38fa
	cmp	r3, r2
	beq	boot
	ldr	ip, before	@ all other callers: what the jump did before
	add	ip, pc, ip
1:	bx	ip

still:	cmp	r0, #MODE
	beq	2f
	cmp	r0, #1
	addeq	lr, lr, #(0x59d264 - 0x59d23e)
	bx	lr
2:
	mov	r3, #(0x59d256 - 0x59d23e)
	b	open
movie:	cmp	r0, #MODE
	beq	3f
	cmp	r0, #1
	addeq	lr, lr, #(0x5a55bc - 0x5a55a2)
	bx	lr
3:	mov	r3, #(0x5a55ba - 0x5a55a2)
open:	add	lr, lr, r3
	sub	sp, sp, #8
	str	lr, [sp, #4]
	mov	r0, #0
	str	r0, [sp]
	mov	r0, r4
	adr	r1, view
	adr	r2, func
	adr	r3, none
	ldr	ip, special
	add	ip, pc, ip
4:	blx	ip
	ldr	lr, [sp, #4]
	add	sp, sp, #8
	bx	lr

boot:	cmp	r0, #MODE
	beq	5f
	cmp	r0, #1
	addeq	lr, lr, #(0x5b3916 - 0x5b38fe)
	bx	lr
5:	add	lr, lr, #(0x5b3914 - 0x5b38fe)
	push	{r3, lr}
	ldr	r0, [r4, #4]
	ldr	ip, [r0]
	ldr	ip, [ip, #0x98]
	adr	r1, func
	adr	r2, none
	mov	r3, #0
	blx	ip
	pop	{r3, pc}
	.ltorg
@ pc reads 4 bytes behind the labels 1 and 4
before:	.word	0x1481f1 - CAVE - (1b - start) - 4
special: .word	0x14a049 - CAVE - (4b - start) - 4
	.align 2
view:	.asciz	"view/SCALAR"
	.align 2
func:	.asciz	FUNC
	.align 2
none:	.word	0
end:
