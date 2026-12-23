# Nokia C6-01 (RM-718) bring-up

Nokia C6-01 (type RM-718; RM-601 is the same phone with 850 MHz 3G support, same OMAP3430 board):
**Symbian^3** (PR1.0 at launch; Anna/Belle upgrades exist), EKA2, on a
**TI OMAP3430** (ARM Cortex-A8). 360x640 AMOLED capacitive-touch display, slide-out full QWERTY,
256 MB RAM. It is the Symbian^3 sibling of the C6-00 (RM-612, S60 5th, ARM1136/RAPIDO — a
different platform; do not confuse the two).

Unlike the EKA1 boards (no public datasheet, modelled from the phone's own code), the OMAP3430
has a published TRM, so the peripheral bases below are documented values, not guesses.

Marks: **[TRM]** from the TI OMAP3430 TRM, **[I]** inferred/unverified, **[V]** verified in
firmware or a run.

## State

**Scaffold only** (first step, `-M nokiac6`, `src/qemu-ngage/hw/arm/nokiac6.c`): Cortex-A8 CPU,
256 MB SDRAM at the SDRC base, a raw core image loaded there with a configurable entry point
and XIP-mapped at physical 0 (GPMC CS0 ROM, see below), and the UART3 console (a real 16550a).
Every other address falls into logging stand-ins in the 9210 idiom (`nokiac6.unmodelled` over
the whole space, named blocks layered above): accesses are logged once per word (`-d unimp`),
written values are kept. The next device to model is chosen from that trace.

First trace (111.040.1511 via the workflow below, run 51121168114) [V run]: 14,988,429 logged
accesses in 60 s, **all** in `nokiac6.unmodelled` — no L4/INTCPS/EMIF access at all. The stub at
image+0x1004 reads/writes physical `0x00..0x28`, branches into `0x28`, and (with only the logger
at physical 0 returning zeros) slides through `andeq r0,r0,r0` space forever (pc == address,
reaching 0x0392d1f4 in 60 s). So the early code expects the image XIP-mapped at physical 0, not
only in SDRAM; the image was first aliased there (`nokiac6.flash`, writes landing in the RAM
copy [I]). Second trace (run 51125660602) [V run]: the alias served all physical-0 accesses
(none logged), but boot then escaped to a Thumb slide at 0xeb000774 in unmodelled space
(13,652,163 lines, still no peripheral access) — consistent with the stub's writes to header
words 0x00/0x04 corrupting the RAM copy those words are later re-read from. The flash window
is now a ROM region (writes dropped, like NOR).
Third trace (run 51129980969, ROM window) [V run]: **51 logged accesses in 60 s** (2,814 bytes)
— boot now runs real code for most of the minute instead of sliding. First access: a write of
`0xea0006be` (a branch instruction) to VA `0x30003810` from physical pc `0x1b04` (vector-
installation-shaped); top pc `0x1dc0` x32. Hypothesis: exception vectors/patching proceeded
and the CPU now spins polling a status bit our loggers return as 0 (the per-word cap hides the
loop after 16 hits per word).
Trace 4 (same 51 accesses, read in full via the annotation) [V run 51131223493]: branch-
instruction writes building a vector table at VA 0x30003800 (slots +0x10..+0x1c = `b`/`bl` to
0x300052c8/0x30005600), a descriptor table at 0x30003ed0.. (pointers 0x30003810, 0x800001d3,
0x1cec...), `W 20033344 = 1`, then a spin at pc 0x1dc0 reading PA 0xeb000778/0xeb00077c — the
very `bl` encodings just written, now dereferenced as pointers (16 hits each = logger cap).
No peripheral access yet. The workflow also disassembles image+0x1000..0x2000 (ARM+Thumb
into the bundle, ARM excerpt annotated). From the ARM view [V disasm]: at 0x1b04 an
`stmia r9!,{r0-r3}` writes the four branch words to `*0x1df4` (= VA 0x30003810); CP15 ID/SCTLR
are read (`mrc`) and saved into the 0x30003ed0 table; at 0x1bc0 `r1 = [0x30003818]` (the `bl`
encoding 0xeb000778) is passed to the routine at 0x1dbc. That routine's body [V disasm] is a
**tagged linked-list walk**: `ldm r1,{r2,r3}` reads tag=`[r1]`, next=`[r1+4]`; tag 3 follows the
pointer at `[r1+8]`, tag==r0 (wanted) returns the node, tag 2 returns NULL, anything else
advances `r1 += [r1+4]`. In QEMU the node address 0xeb000778 reads back tag 0 / next 0 (the
unmodelled stand-in returns 0 for never-written words), so `r1` never advances: an infinite
loop, exactly the observed spin. The walk is first entered from the helper at 0x1cd8 (`lr` =
0x1cec in the trace), which loads `r1 = [0x30003818]` at 0x1ce4. What VA 0xeb000778 resolves to
on hardware (MMU state / early mappings set up by `mcr` writes) is the next evidence to pull:
the workflow now also annotates all CP15 accesses in image+0x1000..0x2000 and the setup slices
around 0x1aa0..0x1d28 (incl. the 0x1cd8 body).

Disassembly follow-up (run 51138097719) [V disasm]: the helper at 0x1cd8 calls the walk with
wanted tag 4 first (its `lr` = 0x1cec in the trace), dereferences `[node+8]`/`[node+12]` of the
hit and derives the context base `sl = [node+12] + [node+8] - 0x300000`; the main flow then
walks the same head for tags 22/13/10. CP15 in image+0x1000..0x2000: **no TTBR/DACR writes** —
only cache/TLB maintenance (`mcr c7`), SCTLR writes that bic-clear the I/D-cache bits
(0x1f50/0x1f64) and a `sub pc,pc,r6` relocation jump (0x1f68), plus early `mrc c1`/`tst #1`
tests of SCTLR.M against ROM bases 0x80000000/0xF8000000 (0x14f4/0x1510). So at walk time either
the MMU is still off (the QEMU path: reset SCTLR.M=0, VA=PA) or tables were installed before
image+0x1000. The node at 0xeb000778 is therefore most plausibly a physical ROM location
(flash mapped at 0xEB000000). Next evidence: the image words at +0x778 themselves (the workflow
now annotates +0x700..+0x800) — a tag-4-reachable node there justifies aliasing the ROM at
0xEB000000 the same way it is already aliased at physical 0.

Hexdump follow-up (run 51139707896) [V hexdump/disasm]: image+0x0 holds the ROM reset-vector
table — the stub's four words are copies of vectors 0–3 (branch encodings confirmed) — but
image+0x778 is code, not a list node, so VA 0xeb000778 is **not** flash+0x778 under any base
mapping. The MMU-state slice (0x14cc+) shows the stub building its own software page tables
(L1 base at `[sl+12]`): a VA→PA helper that walks descriptors (with MMU on, scanning the ROM
mapping at 0xF8000000 for the matching descriptor), and an install helper (`bl 0x1564` calls)
that panics on an occupied entry. VA 0xEB000000 is therefore one of the stub's own mappings;
what it points at is decided by install callers not yet sliced. Next evidence: the install
helper's region (0x15c0+) and a CI-side scan of the image for a walk head reaching tags
4/22/13/10 with a plausible context base (`[node+8]+[node+12]-0x300000` in the 0x30000000
window). The words at 0x1adc..0x1aff are elided by objdump itself (`...` in the disassembly);
the hexdump now covers them too.

Install-slice follow-up (run 51141361685) [V disasm/scan]: the elided words at 0x1adc..0x1aff
are zero padding. The page-table builder at 0x167c runtime-allocates the L1 table (helper
0xdc4 → `[sl+12]`, memset via 0xd40) and L2 tables, then installs descriptors — so what VA
0xEB000000 points at is decided by install callers in 0x16c0..0x1a00 (next slices). The first
image scan found **no** walk head reaching tag 4 with `sl` in the guessed 0x30000000 window;
rescanning unfiltered (every tag-4-reaching head, ranked by tags 22/13/10/0 reachability) to
separate a wrong `sl` window from a list built at runtime.

Builder/allocator slices (run 51143162169) [V disasm]: 0x167c allocates L1 (`[sl+12]`) and L2
tables, installs `L1[0xF80] = L2|0x11` for VA 0xF8000000 and copies the L1 to a 0xF4000000
window; the relocator at 0x1718 identity-maps the executing section and rebases the context
to VA 0xF0000000 (`sl=0xF0000000`, pointer fields fixed up from a baked offset table ending
0xFFFFFFFF). Helpers 0x1808/0x1858/0x18bc/0x18e8 are an interval allocator over a region table
built at 0x1984 (at `sl+0x1780`) from the list at `[sl+20]`. So the stub's VA map (0x30000000
data, 0xF0000000 context, 0xF4000000 L1 copy, 0xF8000000 ROM) is built by this code; the
0xEB000000 section target is still unseen — likely in the entry region 0x200..0x1000 (now
sliced as well). Operational note: GitHub keeps only the first ~10 annotations per step, which
dropped the hexdump/scan emits in run 51143162169; evidence emits are now split across two
steps, and the tag-list scan is rerun unfiltered with a wider first-tag prefilter.

Entry-slice follow-up (run 51144639885) [V disasm/scan]: entry at 0x200 sets SVC mode, derives
`ip` = image base (position-independent) and calls 0x1b0c **first**; the context-field init at
0x220+ (`[sl+20] = sl+0x1900` region table built at runtime from ROM pairs) runs only after it
returns. The widened CP15 annotation shows the MMU bring-up in the entry region: DACR write at
0xa80, TTBR0/TTBR1/TTBCR at 0xbfc/0xc00/0xc08, SCTLR at 0xa78 — around helper 0x980, which the
0x1b0c flow calls before the walk. No table-build writes appear in the QEMU trace, so under
reset state that path evidently skips/short-circuits (next slices: 0x980..0xc80). Scan v3
(2555 tag-4-reaching heads) is dominated by small-int noise patterns (`sl=0xffd00003`); the
real head must be ranked by `sl` plausibility (0x30000000 window pre-rebase, or 0xF0000000
post-rebase) — scan v4, plus wider tag-3 pointer bases.

MMU-setup slices (run 51145994694) [V disasm/scan]: scan v4 found **0 sl-plausible heads** among
2555 tag-4-reaching offsets — the list is not verbatim in core.bin; it is built at runtime.
Helper 0x980 (called from 0x1b18 before the walk) masks IRQs, invalidates TLBs, calls the
builder 0xcf4 with a ROM config struct at image+0x24cc, then writes PRRR/NMRR (values from
helper 0xd84 indexed into that struct), SCTLR (`(old & ~d84(0)) | d84(1|fallback 0x3005107a)`,
bit0=0 → MMU stays off), DACR=1. A separate TTBR function (0xbdc) sets TTBR0/TTBR1 =
`[sl+12]|d84(8)`, TTBCR=1, and calls 0xcf4 again with all registers saved. In QEMU none of
0xcf4's table writes appear in the trace: leading theory — reset `sl=0`, so context-relative
writes land in the PA-0 ROM window (dropped, silent) and the builder cleanly skips. On hardware
the X-loader hands over a valid `sl` (context struct) and the same code builds tables and the
list. Next: read 0xcf4/0xd84/0xdb4 (0xc80..0x1000), then model the handoff state (sl + zeroed
context RAM) so the stub builds its own tables in QEMU as on hardware.

Builder correction (run 51147639608) [V disasm]: 0xcf4 is **not** a table builder — it is a
D-cache invalidate-all (MIDR variant → set count, `mcr c7,c6` set/way loop). Helper 0xd84 reads
a key-value ROM struct (at image+0x24cc, via r6): pairs scanned until key == index or a
negative key ends the table (returns the index = caller-side error). Helper 0xdc4 is the tricky
one: it reads a table-index byte from `[lr]` — the first byte of the `mov lr,#N` instruction
right after each `bl 0xdc4` (which doubles as the panic error code) — and returns
`table[idx] + [sl+32]`, table = `[sl+28]` (a ROM pointer table at image+0x26c4). The TTBR
function's tail is the MMU-enable sequence: SCTLR |= `0xd84(3)` (fallback literal 0x00c02805,
M bit set) after an `add pc,pc,r9` relocation jump. So 0x980 needs no `sl` (cache/CP15 prep
only — matching the clean QEMU trace), and whether the walk runs MMU-off on hardware hinges on
the TTBR function's caller (entry path 0x340..0x980, still unsliced). Next evidence: hexdump of
the ROM structs at +0x2400..+0x2900 (key-values, dc4 pointer table, region pairs), entry-path
slices 0x340..0x980, and scan v5 (deeper chains, pointer-like field ranking). Correction to the
previous paragraph: no `sl=0` doorway is needed to explain 0x980.

Entry-path follow-up (run 51149067722) [V disasm/run]: the entry chain is now fully decoded.
Image+0 branches to 0x1b00 (stamps the four vector words to 0x30003810), then 0x200 sets SVC,
derives `ip` = image base and calls setup A (0x1b0c) first. Setup A calls 0x980 with
`r1` = &image+0x24cc, installs stack 0x30003f00, then the tag-4 helper (0x1cd8) derives
`sl = [node+12] + [node+8] - 0x300000`; setup A itself stores `[sl+28]` = ip+0x26c4 (the dc4
pointer table) and `[sl+32]` = ip, copies the stamped vectors into `sl+0x1000+0x78/+0x708`,
saves MIDR/SCTLR, then walks tags 22/13/10 storing `[node+8]` to `sl+0x1000+92`, `[sl+76]`,
`sl+0x1000+0x720`. The dc4 mechanics are exact: push {r0,r1,lr}; index = byte at `[lr]`
(the `mov lr,#idx` after the call); the saved-lr slot is overwritten with
`T[idx] + [sl+32]`; pop {r0,r1,pc} tail-jumps there with `lr` still pointing at that
`mov lr,#idx` (which sets the panic code on return). The TTBR function (T[13] = 0xbdc) is
dispatched from the relocator at 0x176c, before the `sl` rebase to 0xF0000000. Scan v5
(1024-hop walks, pointer-like ranking) still finds no plausible verbatim list: the X-loader
builds it. Modelling: traces show VA-0 XIP execution (`ip` = 0), so the context struct at image+0x19e4
lives inside the flash window and must be writable RAM — but a fully writable window breaks
the entry stub (its pair-compaction writes at VA 0x00..0x28 persist in the executed copy and
boot diverges before the vector stamp into a Thumb slide at 0xEB010000, run 51152985686), so
the window stays ROM with a writable RAM overlay over VA 0x1000..0x4000. The board also
synthesizes the minimal 4/22/13/10/2 tagged chain at PA 0xEB000778 (tag-4 fields split
[n+8]=ip, [n+12]=0x3019e4 so `sl` lands on image+0x19e4; tag values the walk merely stores
are 0 pending a sliced consumer; tag 10's [+8] points at a descriptor array (0xEB000800, terminator-only — see run 51173223067 below)). The context template at image+0x19e4 is code (the region
builder), not a data template: the struct overlaps image bytes by design, as in the SDRAM
copy on hardware. Next evidence: the boot trace past the walk, and the entry function
around image+0xf40..0x1030.

Walk milestone (run 51154331087) [V run]: with the synthesized list the trace grows to 99
lines and setup A completes — the tag-4 helper derives `sl`, the stamped vectors are copied
at 0x1b78, the 0x2638 cache dispatcher touches the control block at 0x20033340
(`W 20033354 = 0`, `R 20033350`, `R 30003804`), and tags 22/13/10 all walk — then the CPU
spins silently (no further unmodelled traffic). Candidates: the panic self-loop at 0x1ad8
reached from region handling that assumes hardware ip-relative bases (0xf4c panics when a
region base exceeds r0 = ip; under VA-0 execution the pc-relative identity checks in the
J-loop pair processing also diverge from the ip = 0x80000000 hardware flow), the 0x10b0
validation walk, or a builder allocator panic. To locate the spin the board gains an opt-in
`pcsample=` host-clock PC sampler (off by default; the firmware workflow enables 250 ms) and
the trace distil widens to 56 first-distinct accesses plus the top-5 PCs (sampler excluded
from the distinct list). Evidence slices now include the T[1]/T[3] region-table builders,
the T[2]/T[4]/T[6] dc4 helpers, and the literal pool at +0x1e00.

Panic located (run 51156531317) [V run]: the sampler's top PC is 0x1ad8 (239 samples) — boot
Panic caller (run 51157951991): `0x1d64` (called last in setup A) copies the tag list to `sl+0x1088` — for each node, `[n+4]` bytes starting at the tag word, 0x300-word guard `blmi 0x1df0`. Our terminator's `[n+4]=0` never decrements to 0, so it overruns into zero RAM and hits the guard panic. Fix: terminator `[n+4]=4` (copies the end tag, stops). T[2]/T[4] are `mov pc,lr` NOPs; T[6] (0x2184) completes the region table from tags 9/16 (absent In our list — fixed pairs only).
Panic caller refined (run 51159790654): with the terminator fix, boot passes setup A (96k-line log) and the panic sample shows lr=8 — the `bl 0xdc4` at 0x92c (end of mode-stack setup) dispatches dc4(8) to T[8]=0x24f4; the panic is reached with lr still 8, so T[8]'s path panics right after a `mov lr,#8`. T[8] is now sliced (0x24c0..0x25c0).
Run 51161122992: T[8] (0x24f4) decoded — an initial `bl 0x2638` dispatcher(4), then a series of `bl 0x136c`/`bl 0x130c` table copies (dest literals 0xc6800000/0xc60f0000/0xc6200000, counts 12/20) and field stores to `sl+0x1000`. Those copies write page-table words to unmapped `0xC6xxxxxx` VAs, one unmodelled log line each — that is the 96k-line log. The panic locus narrows to T[8]'s tail (past 0x25c0) or the 0x130c/0x136c copy helpers; both are sliced next run.
Run 51162425656: T[8]'s tail returns cleanly to 0x930 (then `mov pc,lr` via `[fp+16]` with r0=ip, r1=sl); the copy helpers decode to chunked 1MB copies in 0x136c/0x130c over 0x1380, which panics at 0x13bc (`blne 0x1df0`) if an L1 slot `[sl+12]+(r0>>18)` is already occupied, and otherwise calls dc4(10)/dc4(12) into the unsliced 0xae8..0xbdc gap. The 96k unmodelled lines have no PC hotter than x24, i.e. they are not tight stub loops — execution is sliding through unmapped space before parking at the panic loop. The distil now also captures the last distinct accesses (just before the slide/panic).
Run 51164219937: last-distinct works and shows the end state — a Thumb slide at `0xFFFFFFD6+` (2-byte fetches, zeros). T[12]=0xae8/T[10]=0xb00 decode benign (TLB maintenance, L2 descriptor translation). The slide must start at a bad jump (candidate: `mov pc,lr` via `[fp+16]` at 0x940, fed by the region pair-loop, or a wild tag-list field): the distil now captures the first access from a PC outside the stub (>= 0x3000) with preceding context, and the pair-loop region is sliced.
Run 51165476851: the first-wild snapshot pinpoints the divergence — legitimate stub flow reads `[0x30003818]` (= 0xeb000778, the X-loader list head) at pc=0x2878, and the next fetch is Thumb at 0xFFFD1208, then the zero slide. So code at 0x2878 (past the dc4 dispatcher, previously unsliced) loads the list-head pointer and jumps wild. The pair-loop at 0x1984 decoded meanwhile: it seeds the region table at sl+0x1780 from pairs at [sl+20]. Next: slice 0x2780..0x2880 to decode the jump.
Run 51166534666: the wild-jump slice annotation was dropped by GitHub's per-run annotation cap (19 kept of 20 emitted incl. a system warning); the slice moves to the second evidence step and the TRomHeader hexdump emit is dropped (values already recorded above).
Run 51167827528: the wild-jump slice is STILL absent after the move (18 annotations, under any cap) — so the `sed /^ *2780:/` pattern matches nothing in disasm-arm.txt (the line never starts an output line there, unlike every other slice). The slice now comes from `objdump --start-address=0x2780`, with a one-run DEBUG emit of the disasm head/tail; the tag-list scan emit is dropped (scans v1-v5 never found a head).
Run 51169568066: the --start-address slice lands. Function 0x27f0 walks tag 10 (`bl 0x1dbc` at 0x2804, `bleq 0x1df0` if absent — our synthesized node satisfies it), takes r4=[node+8] (= 0 in our list), aligns it into a {base,size} pair stored at sl+0x1388, then reloads the list head via [0x30003818] at 0x2878 (the first-wild read) and jumps wild on the derived pointer. So tag 10's [+8] field is a real base/size the X-loader supplies; ours is 0. (Quirk: the full-file disasm has no `2780:` line at all per grep, though its tail reaches 0x28fc — the --start-address form works regardless.)
Run 51170706918: 0x27f0 dereferences tag10[+8] as a header struct — `[r4]`/`[r4+4]` fields form an end pointer, and 12 signature bytes at `[r4+20]` are compared against two expected strings (image+0x32f6 and +0x2d30) with exits to 0x29fc/0x2958/0x2a8c/0x2a94. With [+8]=0 it reads the stub's own first words and jumps wild. Next: decode those exits and strings, then set tag10[+8] to the header's VA in our VA-0 execution (likely image+0x80, whose +0x8c word is iRomBase 0x80000000).
Run 51171977427: signature strings read — image+0x2d30 = "UPDAPP" (the operative 12-byte compare; loop stops at the NUL), mask literal at +0x2d3c = 0xfff, stamped-base literal at +0x2d38 = 0x30003810. The +0x32f6 candidate is not ASCII (region-pair-like words), so the first compare is likely a binary magic or dead path. The extended slice truncated at GitHub's message cap (~116 lines); rotated to the exits 0x2980..0x2b00. Plan: synthesize the header struct tag10[+8] points to inside the xloader RAM window with "UPDAPP" at +20 once the exit paths and [+0]/[+4] field semantics are decoded.
Run 51173223067: exits decoded — 0x27f0 iterates 32-byte descriptors at tag10[+8] (`add r4,#32` loop), merging accepted regions into the table at sl+0x1388 (overlap-trim loop at 0x2a18) and finishing at the [+20]=0xFF terminator (0x2a94). Signatures: "UPDAPP"/string1 -> size forced to 0x1000 at r5; "DSP0" -> end r5+0x260000; "RAP3" -> entry skipped; no match -> [+4] size as-is. Modelled: tag10[+8] = 0xEB000800 pointing at a terminator-only descriptor in xloader RAM (real region entries may be needed once a consumer is reached).
Run 51174516006: with the descriptor terminator, 0x27f0 returns cleanly — the 96k-line Thumb slide is gone (410-line log, no wild PCs), and boot parks at the panic loop after subsequent access-free stub code. The panic sample's `lr` (the caller) fell past the annotation head; the annotation now greps it out explicitly.
Run 51175747401: panic sample now visible — `lr=00000008` at the spin (same as the slide era). The slide-era wild Thumb target is identified in the image data: literal [0x2d40] = 0xFFFD1209, used by wrapper 0x2aa8 (`bx r4` at 0x2ad0, called from 0x27c0 only when 0x2bb4 returns nonzero — this run it returned 0, hence no slide). Post-0x27f0 the panic is reached access-free with lr=8, consistent with the dc4(8) return path 0x930 (`mov lr,#8`) -> 0x934 (`ldr lr,[fp,#16]`) -> 0x940 (`mov pc,lr`) jumping to a target of 8. Next: decode the wrappers and the S6 tail-jump setup.
Run 51176971854: wrappers 0x2aa8/0x2ae4/0x2b20/0x2b5c decoded (all `bx [0x2d40]` Thumb calls expecting r0=1 after a 0x2b90 cache-flush preamble). S1 (0x340..) decoded locally: dc4(3) returns r9=0x2054, a region-pair template copied into `[sl+0x1800]` (16-byte entries until r2=0), then walked with allocator 0x112c storing end VAs back into the r4 slots; fp=[sl+24] there. Mechanically, `mov lr,#N` data words execute for real when T[N] returns via `mov pc,lr`. So `lr=8` = dc4(8) returned to 0x930, then `ldr lr,[fp,#16]` loaded 8 and `mov pc,lr` jumped to VA 8. Next: template words at +0x2054, the S6 caller/fp setup (0x740..0x840), and 0x2bb4.
Run 51178136613: the +0x2054 template is all zeros (immediate terminator), so the [sl+24] table is empty and `[fp+16]` keeps whatever the pair machinery leaves in the overlay span. To name the writer (and the exact word the 0x940 jump loads), the board now routes VA 0x31e0..0x3300 (the [sl+24]/[sl+20] tables) through the logging stand-in as `nokiac6.trace`, preloaded with the image words.
Run 51179419948: zero `nokiac6.trace` accesses — the pair-table machinery (and the `0x340..` mega-function setting fp from `[sl+20]`/`[sl+24]`) never runs; boot diverges before it, last accesses at 0x27f0's push, so `lr=8` is not from the 0x940 tail jump. The callers of 0x27c0/0x27f0 are likely in the never-sliced entry continuation (image+0x200..0x340) — sliced next.
Run 51180595635: entry continuation (0x200..0x340) decoded — setup A returns to 0x220, stores [sl+20]=sl+0x1900 / [sl+24]=sl+0x1800, memsets [sl+0x1800]+0x400 via 0xd40, then dc4(1) T[1] pair loop into the [sl+20] table, and at 0x2f8 checks [sl+36] bit31 (set when a region overruns pc-relative) to fall into the 0x340 mega-function. But the 0x260 memset never executes (zero trace hits), so boot diverges in setup A's tail (0x1c30..0x1ca0, the one unsliced gap) before returning — 0x27f0's caller is still unknown. Both gaps sliced next.
Run 51181840823: setup A tail decoded — `bl 0x1d64` (list copy), `bl 0x27c0`, `bl 0x1d2c`, `bl 0x27f0`, a poke/readback at 0x20030300, walk(0) result stored, then `ldmfd sp!,{pc}` returns to the 0x220 continuation (post-0x2bb4 area holds the signature-string table: SOS-CORE/SOS-USER/...). The cache dispatcher (0x2638) is stack-balanced (it appends {arg,0} pairs to a 256-entry log at sl+0x1000). Yet the continuation memset never runs, so setup A's return may land wrong if its prologue push list mismatches the single-register epilogue. The sampler now also reports sl/sp; setup A head sliced next.
Run 51183430490: setup A head decoded — `mov sp,lr` parks the 0x220 return in sp across `bl 0x980`, then `mov lr,sp`, sp switches to 0x30003f00 ([0x1df8]) and `stmfd sp!,{lr}` — the prologue is sound and the epilogue matches. Panic sample: sl=0x19e4 (correct) but sp=0x00000000 — the stack is unwound to zero by panic time. The walk at 0x1dbc is likewise clean (balanced push/pop; not-found returns NULL at the tag-2 terminator; panic only via callers' `bleq 0x1df0`), and the memset helper 0xd40 is a clean word loop. Last trace activity is still 0x27f0's walk: the 0x1c40 push, the 0x20030300 poke and the 0x20500100 peek never log. Next: slice the setup A middle (0x1bb0..0x1c1c, the one unsliced gap) and the panic-spin region (0x1a90..0x1b10); the sampler also reports r0/fp, and the trace window widens to the whole context span (VA 0x1000..0x4000).
Run 51184786030: root cause of the post-0x27f0 divergence found — a model artefact, not firmware logic. With the tracer on VA 0x1000..0x4000, fetches at 0x2a94 (0x27f0's finish: `add r0,fp,#904; pop {r1-r9,sl,fp,ip,lr}` at 0x2aa0) read tag-list words (0, 0, 0xa): the 0x1d64 list copy (dest sl+0x1088, source [sl+0x1080]) had overwritten XIP code at 0x2a6c..0x2ab4 because our synthesized tag4 split (0 / 0x3019e4) put sl=0x19e4 inside the image window. On hardware the context struct lives in a writable SDRAM copy of the image at 0x30000000 — setup B rebases sl to 0x300019e4 from tag4 {[+8]=0x30000000, [+12]=0x19e4} — so the copy lands in data RAM. The board now mirrors the context span at VA 0x30001000..0x30004000 (preloaded with image words) and the tracer follows it there (fetches stay on the silent ROM). Setup A head/middle, the 0x1dbc walk and the 0x1d64 copy are all decoded clean and balanced; the panic spin is `sub pc,pc,#8` at 0x1ad8. Execution should now return from 0x27f0 into the 0x1c40 poke sequence and the 0x220 continuation.
Run 51187062739: it does — the 0x260 memset runs (256 stores at 0xd44), the pair loop fills [sl+20] from T[1]'s tag-4 conversions, and the 0x340 mega-function runs through the template copy (0x390), the [sl+24] allocator walk (0x3c0) and the [sl+20] sum (0x474) to the validator call at 0x488, where it panics `bleq 0x1df0` at 0x1088 (lr=0x108c): PA->VA translator 0x1070 walks [sl+24] and hits the size-0 first entry. Cause: the template at image+0x2054 (pointer returned by dc4 T[3]) is all zeros in the extracted image — the X-loader fills it in the RAM copy on hardware — so [sl+24] stays empty. Also with the corrected tag4 split sl=0x2fd019e4 (the -0x300000 in setup B's formula), so the mirror/tracer move to VA 0x2fd01000; the board seeds the overlay template with one identity SDRAM region {0x80000000, 0x10000000, 0, 0x80000000} + terminator. T[1] converts tag-4 nodes only ({[+12]|1, [+8]} pairs from the 0x1d64-copied list); the pair loop's fp starts at [sl+20] (sl+0x1900), and [sl+156] is stored -1 by the continuation itself, so the 0x420 append loop never runs.
Run 51188360541: template synthesis works — the validator passes, the L1 builder (0x167c) and relocator fixup walker (0x1a94) run (fp-table bases {0x4000, 0x30000000, 0xf4000000} at sl+0x1fc0, dc4 calls around 0xdc4) — then boot faults back to the stub and re-enters with warm-reset registers (stamp head 0x11), diverging into the panic spin. The relocated code/context window (VA 0xF0000000, relocator 0x1718 -> dc4(13) TTBR install) was unmodelled catch-all zeros. The board now maps 64 KiB RAM there preloaded with the image head. Note the run log now contains two boots; sampler/annotation tails describe the second.
Run 51189408261: identical outcome (the 0xF0000000 preload changed nothing). Relocator decoded: identity-maps the current section, `dc4(13)` TTBR install, sl=0xf0000000 rebasing, then a fixup loop (table at 0x17e8: offsets 0x14/0x18/0x2c/0x28/0x9c rebased by the sl delta; [sl+28]/[sl+32] converted VA->PA; 0xffffffff finale calls dc4(5) and returns). That finale is the killer: dc4(5) tail-jumps to T[5] at image+0x2064 — exactly where the region-template terminator quad zeroed the overlay — so T[5] slides through zeros and faults to the stub. The board now relocates T[5] to overlay VA 0x2e00 and points dc4 table[5] there (overlay, mirror, reloc preload). (Also fixed: the trace logger's display base still said 0x30001000, shifting logged mirror addresses by +0x300000 since PR #47 — sl was 0x2fd019e4 all along.)
Run 51190882110: still byte-identical — the T[5] relocation (present on master) changed nothing, so boot #1 does not die at the dc4(5) finale: its last logged accesses are a fixup-walker pop at 0x1a34 (stack at sl+0x1fc0, bases {0x4000, 0x30000000, 0xf4000000}) and dc4 mechanism writes {0x3000, 0} at sl+0x1fc4/ac with [sl+28]=0x26c4/[sl+32]=0 reads — then silence until the stub re-entry. (The tr->base fix was lost twice to parallel same-file edits racing; applied solo now.) Next datum: the fault itself — the boot now runs `-d unimp,int,cpu` and the distil surfaces the first taken-exception lines (type, EL, FAR-ish, pc dump) in the boot-trace annotation.
Run 51191948289: `-d cpu` floods (109M lines of per-TB dumps in the panic spin) — dropped, `-d int` kept. The int lines are decisive anyway: boot #1 takes NO exception — it leaves via a normal branch (dc4 mechanism access pattern at 0xdc4/0xdcc/0xdd4/0xde0 around a stored {0x3000, 0} pair at sl+0x1fc4) into the stub stamp at 0x1b00, i.e. a deliberate warm restart (cf. `b 0x1b00` at 0x1f90). Boot #2 then dies by repeated alignment aborts (`...with ESR 0x25/0x9600003f`, `DFAR 0x11` — the walk from head 0x11 does an unaligned ldm with SCTLR.A set) before reaching the panic spin. Next: dc4 body slice (0xdc0..0xe80) and the bytes at the dc4 target VA 0x3000 (slice window widened to 0x3400). Trace display addresses are now true VAs (0x2fd0xxxx).
Run 51193195878: dc4 body decoded (`push{r0,r1,lr}; idx=byte[lr]; str table[idx]+[sl+32] over saved lr; pop{r0,r1,pc}` — the {0x3000, 0} trace writes are the caller's saved r0/r1, not the target). The dc4 table at image+0x26c4 has a 15th entry at +0x26fc: 0x800031f0 (an SDRAM VA, not code) — a wild index there would execute silent SDRAM data, matching boot #1's silent gap before the stamp; VA 0x3000 itself holds a structured data table ({0x50000, 0x11000} pairs). The distil now also captures dc4 jump targets (3rd read of each pc=0xde0 pop triple; first 4 + last 4) to name boot #1's exit jump. Slice-a rotates to the mega-function tail jump at 0x930 (0x8c0..0x980).
Run 51194387337: tail jump decoded — mode stacks are set up from [r5+16..31] (SVC/Abort/IRQ stack tops+sizes filled with 0xdd bytes), then `dc4(8)` (byte at 0x930 = 8), `ldr lr,[fp,#16]`, `mov pc,lr` — a tail jump through [fp+16] into the relocated next phase (literals at 0x944 are 0xF0000000-window bases). With our one-entry template, [fp+16] is the terminator quad's first word (0), so the jump goes to VA 0 — wild. The dc4-target capture shows the last legitimate calls ending at T[4] (0x2180) followed by garbage targets (0x09080004, 0x40000, 0x3000; probable triple misalignment from partially-logged pops — cap raised 600->3000). Next: slice the mode-stack setup (0x640..0x780, 0x780..0x8c0) that builds the fp/r5 tables [fp+16] is read from.
Run 51195626909: mode-stack setup decoded — a bitmap scan over a region table allocates stacks into [sl+0x68] descriptors ({top,size} pairs), installed via 0x130c at 0xF2000000-window VAs; fp remains the [sl+20] VA from 0x46c across the relocator (stale after the sl rebase, i.e. mirror VA 0x2fd032e4), so [fp+16] is the mirror word at image+0x32f4 = 0x11000 (structured-table data) — the wild tail jump. Hardware supplies a real code VA there from a third tag-4 pair (our list has one tag-4 node). The board patches that mirror word to the XIP next-phase entry 0x980 (identity section 0).
Run 51197823989: fp-load gap (0x540..0x640) shows no fp reload — fp stays the [sl+20] VA from 0x46c across the relocator, and the [sl+20] table at sl+0x1900 is never written by firmware (the 0x430 append loop is dead with [sl+156]=-1), so [fp+16] reads image data 0x11000 through the mirror span. But the traced window (priority 2) shadows the mirror with its own ROM-preloaded backing, so PR #54's ctxhi patch was invisible to reads — the board now patches the tracer backing word at offset 0x22f4 as well. (Alternative still open: 0x11000 is hardware-correct and image+0x11000 is real phase-2 code; if the 0x980 jump still slides, dump image+0x11000 next.)
Run 51200287648: tracer-backing patch also byte-identical (1405 lines) — the [fp+16] slot is exonerated entirely; image+0x11000 dumped: structured data pairs {0x01666xxx, 0x01010xxx}, not code. Boot #1's divergence is therefore before the tail jump (legit dc4 prefix ends before dc4(6) at 0x464). Evidence fix: the distil now emits a `boot1 tail` section (last non-sampler accesses before the second stub stamp) and the dc4-target total, to localize boot #1's exit point.
Run 51340478198: boot #1's tail ends with relocator-walker reads (pc 0x1964/0x1974/0x1a34/0x1a64), then a dc4 call whose pop targets T[1]=0x1fa4 — the tag-conversion routine. After that pop boot #1 has no further traced accesses (T[1] runs in silent spans: overlay code, X-loader list, buf at 0x2048) before the warm stub re-entry, so the exit is inside/just after T[1] (its walk over our synthesized tag list, return path, or a wild return into the stub). The garbage dc4 pops belong to boot #2's slide. Next: slice T[1] (0x1fa0..0x20a0) and the walker tail (0x1a00..0x1b10); boot1-tail annotation widened to 40 lines with counts.
Run 51341845385: T[1] decoded (wait on *[0x10001f00] vs magic 0xdeb0deb0 at [0x2044], then walk-copy tag-4 pairs {[n+12]|1,[n+8]} to buf [0x2048]=0x30003820, {0,0} terminator, pop-return). Walker tail shows allocator functions at 0x1984/0x18e8 with epilogue pops at 0x1a18/0x1a34/0x1a90. Boot #1 (1142 accesses): allocator descriptor reads (0x1848/0x1960-74), a 0x1a34 pop, then a dc4 call (r0=0x3000 pushed) whose pop reads stop after r0/r1 — LDM pc-slot accesses never reach the trace, and no T[1] body accesses follow, so that pop does not enter T[1] (0x1fa4's push writes would log). Boot #1 exits at that dc4 pop, target unknown (idx byte read in a silent span). Only 7 dc4 pops in the whole log. Next: slice relocator+fixup loop (0x1700..0x1800) and allocator head (0x1800..0x1900) to identify the call site after the 0x1a34 epilogue.
Run 51343081456: relocator decoded — dc4(10) at 0x174c, dc4(13) at 0x176c, fixup loop 0x178c over table at 0x17e8 (entries carry CPSR flags in top nibble; 0xffffffff terminator → 0x17cc: `mov r2,#5; mov r0,r6; bl dc4` with idx byte 9 at 0x17d8 → dc4(9) dispatch handler 5, then `ldmfd sp!,{lr}; add pc,lr,r9` back to relocated mega continuation). The 0x1a14/1a1c/1a38/1a44/1a6c "allocator epilogues" are actually dc4(9) dispatch handlers 0-4 (jump table at 0x19fc, fp=[sl+40] set by dispatch at 0x19e4); the bump allocator proper is at 0x1808/0x1858. Boot #1's tail (handler exit pop at 0x1a34 → dc4 push r0=0x3000) does not match the relocator finale's r0=r6 delta, so the exit dc4 call is a different site (possibly another dc4(9) call with r2=1/2/3, whose continuation calls dc4 with r0=0x3000). Open micro-mystery: accesses to stack slot [sp+8] (dc4's str at 0xddc, LDM pc-loads) never appear in the raw log — probe counters added to the distil to confirm. Next: slice dispatch+handlers (0x19e0..0x1a90) and handler-5 tail (0x1a90..0x1b10).
Run 51344269199: probes — `2fd039b0`=16, `pc=ddc`=4, `pc=1fa4`=10 (T[1] push executed once), dc8/dd0=0: [sp+8] accesses do exist in the raw log, just not at boot #1's final dc4. Handler 5 (0x1a94) adds r0 (delta) to five [fp+..] context words then pops. Boot #1's last handler is H3 (store [fp+76]=0x2400 at 0x1a64, loop back to 0x1a2c pop at 0x1a34); its dc4(9) caller's continuation then calls dc4 with r0=0x3000 — the exit pop. Next: grep all dc4 call sites in the full disassembly; slice the 0x1234 trampoline area and the tag-walk helper (0x1d00..0x1e00).
Run 51345671121: dc4 site grep (first half) — continuation: 0x26c dc4(1) after the 0x400 memset, 0x2a4/0x2b8 dc4(2) around the 0xde4 helper; mega: 0x494 dc4(9) r2=0 (dispatch H0), 0x4a0 dc4(9) r2=1 (H1: stores {sl,0x2000} at [fp+68], returns r0=sl → the 0x4a8 assert passes, 0x1234 not taken). 0x1234 is a copy/fixup routine (delta-apply loop like the relocator's), not a dc4 trampoline. Boot #1's H3 dispatch (r2=3) site and the final dc4 (r0=0x3000) are in the grep's second half (>0x524) — next run tails the grep and slices the builder (0x1670..0x1718).
Run 51346795566: builder decoded — `dc4(9)` r2=2 at 0x1684 → H2 allocs L1 ([sl+12], r8), memset 0xf4000000/0x4000; `dc4(9)` r2=3 at 0x16a8 → H3 allocs L2 (r7; boot #1: 0x3000, matching the pushed r0), memset 0x1000; then `dc4` idx10 at 0x16c8 (r2=17, r4=12) → T[10]=0xb00 attr, `orr r0,r7,r2` stored to L1 slot for 0xf8000000; idx11 at 0x16ec → T[11]=0xb74, stored to [r7]; 0x136c install; pop return. Boot #1 exits at the idx10 pop (no idx11 pop follows in the trace), so T[10] (0xb00) or its return is the divergence. Note the F4-window memset produces no trace lines (builder runs post-TTBR; the L1 it builds maps those VAs). Next: slice T[10]/T[11] (0xae0..0xbdc) and grep builder callers.
Run 51347935174: T[10] (0xb00) decoded — an attribute builder: if r2<0x80000000 it loads table[r2] (so builder's r2=17 reads image word table[17] at +0x2708), then assembles the L1/L2 descriptor from its bits (cmp r4,#20 tail), `pop {r0,pc}` at 0xb70. T[11] same shape at 0xb74. Builder caller is mega 0x4b4 (pre-relocation). dc4 table confirmed from hexdump (+0x26c4: 0x2610,0x1fa4,0x217c,0x204c,0x2180,0x2064,0x2184,0x24c4,0x24f4,0x19e4,0xb00,0xb74,0xae8,0xbdc,0x800031f0). Yet boot #1 shows no T[10] push writes after the idx10 pop — probes for pc=b00/b74/16c8/b70 added. Next: slice continuation 0x200..0x340.
Run 51349072787: probes decisive — pc=b00/b74/16c8/b70 all 0: T[10]/T[11] never execute in either boot, so the builder's idx10 pop jumps somewhere other than table[10]=0xb00 (base [sl+28]=0x26c4 and addend [sl+32]=0 both trace correctly). The remaining unknown is the entry word actually read at image+0xdd0 (silent overlay span) — or the idx byte. The board gains a traced window over the dc4 table (PA 0x26c0..0x2710, prio 2, ROM-preloaded like the mirror tracer) so entry loads log addr+value+pc. (Also noted: the tracer log caps at 15 lines per address.)
Run 51350198927: **root cause found** via the dtable window — the builder's L2 memset (dest = H3 allocator return VA 0x2000, 0x1000 bytes, pc=0xd44) zeroes VA 0x2000..0x3000, including the dc4 dispatch table at 0x26c4; the idx10 entry load at 0xdd0 then reads 0 and the pop jumps to VA 0 (silent slide to the stub re-entry). On hardware the XIP image lives at a different VA and the low-VA allocation is RAM, so no clash. Modelling fix: the context overlay (VA 0x1000..0x4000) becomes read-only XIP like the flash — context writes go through the mirror span, so only the erroneous memset writes are dropped; the dtable diagnostic window is removed. Boot #1 should now pass the builder (T[10]/T[11] attr calls) and reach the relocator.
Run 51351421514: read-only overlay works — T[10] executes (probe pc=b00=3, b70=3), boot #1 grows 1142→1220 accesses and now ends in code at 0x1570 (handler-pop return pc=0x1570; reads at 0x1578/0x157c/0x1584 incl. [sl+12]=0x4000). Boot #2 also changed: sampler panic lr=0x159c sp=0x2fd03960 r0=0xf40 (was DFAR 0x11 at setup B), still spinning at 0x1ad8. T[11] (pc=b74) still never runs. Next: slice 0x1500..0x1680 (PT-install helpers around 0x1570).
Run 51352588950: the 0x1564 PT-install wrapper decoded — dc4(9) r2=3 (H3 alloc), descriptor = saved r2 | alloc base stored to L1 slot `([caller r0]>>20)` via [sl+12], occupied slot → panic (boot #2's sampler lr=0x159c); then dc4(12), SCTLR test, ROM-section (0xf8000000) free-slot scan. Boot #1 dies silently right after the [sl+12] read at 0x1584: the slot load/store hit VA 0x7d00 = read-only flash (H2's allocator returned L1 base 0x4000, in flash span in our model), so the L1 memset/stores drop and slot checks read ROM words. On hardware the allocator's low VAs (L1 0x4000, L2 0x2000) are RAM. Modelling fix: RAM window at VA 0x4000..0x20000 (prio 2 over flash) for L1/PT allocations; L2 at 0x2000 stays in the read-only overlay (memset drops, dc4 table preserved). Next: slice PT-install head (0x1360..0x1500).
Run 51353773140: lowram works for L1 — T[11] now executes (pc=b74=2), boot #1 reaches PT-install (0x136c): function B at 0x147c does dc4(11)→T11 attr, L2 slot = r7+((r0&0xff000)>>10), occupied check at 0x149c (boot #2 panics there, sampler lr=0x14a0), descriptor store, dc4(12). Boot #1 ends inside T[11] on trace (rest is silent spans). Remaining blocker: L2 allocation returns VA 0x2000 (overlay ROM span) — slot reads see ROM words, stores drop. Next: decode allocator wrapper 0x18e8 (0x1850..0x1984) to see if returns derive from a seedable cursor/region word (mirror) that can be pointed into the lowram window.
Run 51355004141: allocator 0x1850..0x1984 decoded — bump 0x1858 walks the descriptor list rooted at fp (H1's `{sl,0x2000}` at [fp+68], chained +16), align-up cursor, busy-bit on success; wrapper 0x18bc/0x18e8 pick the descriptor whose size matches the align mask (H2 r4=14→0x4000 L1, H3 r4=12→L2). Returns are therefore structural low VAs, not seedable pointers: on hardware the X-loader L1 maps VA 0x2000→RAM and 0x4000→RAM while the XIP image (dc4 table at [sl+28]=0x26c4, T[3]/T[5] code) sits at a different VA. Modelling fix (this change): split page region `nokiac6.page2000` at VA 0x2000..0x3000 (prio 3) — reads return ROM bytes in the protected code/table span (offsets 0x04c..0x800) and a RAM buffer elsewhere (pre-seeded with the ROM page so pre-memset fetches in the gaps still work); writes drop in the protected span, land in the buffer elsewhere (builder L2 memset, PT descriptor stores). A static-MMU identity-table variant was rejected: redirecting the VA 0x2000 page would equally redirect the T[3]/T[5]/table fetches that share it. Next: slice T[13] (0xbd8..0xd48) for the relocator's dc4(13) TTBR install.
Run 51356734941: **regression** — split page landed but boot #1 shrank to 877 accesses (dc4 targets 4, T[10]/T[11] never run): boot #1 now dies in the validator's translator pass (panic lr=0x108c; entries at sl+0x1800 read size 0), and boot #2 dies the same way (the buf persists across warm reset). An early store into a writable gap (offsets 0x000..0x04c / 0x800..0x1000) — dropped by the read-only overlay before — must be changing later behaviour (or gap fetches at pc=0x2828 now see written bytes). Diagnostic (this change): landed page2000 writes log with pc (cap 300) and the distil emits a `page2000 writes:` section; slice-a rotates to the gap code/data (0x2780..0x2900, hot pc=0x2828×100 in both runs). T[13] decoded from the same run: `[sl+12]` L1 → TTBR0/TTBR1, TTBCR=1, SCTLR bic 0x1000 then =0x00c02805-derived value, I/D-cache and TLB maintenance via helper 0xdb4, relocated return `add pc,pc,r9` (r9 = delta from the relocator).
Run 51196694531: the 0x980 patch changed nothing (identical 1405-line boot) — fp is reloaded somewhere in the unseen 0x4dc..0x640 span, so [fp+16] does not come from the mirror slot; the tail-jump target slot moves to open TBD. Also decoded: dc4 T[5] (0x2064) is pc-relative (`add r0,pc,#16/#120` returning tables at 0x2094/0x2108) and its low word is a bitmap header (mask 0xff0 == 0x210 selects the first table); the PR #49 T[5] relocation to a copied span in the overlay therefore returned wrong pointers (0x2e28) — that relocation is reverted: T[5] stays in place, and instead the seeded region template moves to overlay VA 0x2e00 with dc4 T[3] patched (`mov r0,#0x2e00`) to read it there, so the 0x390 copy loop sees the same quad the old 0x2054 seed provided without clobbering T[5].

reaches the panic self-loop and stays there. The panic caller is the next datum: the sampler
now also reports `lr` at the spin (the distil captures the first panic sample into the
first-distinct list), the disassembly window widens to image+0x2900 (the T[1] tail and the
T[2]/T[4]/T[6] helpers sat past the old +0x2000 cut, which silently truncated their slices),
and the hexdump rotates to the TRomHeader fields at +0x80 (the 0x10b0/0xf4c arguments).

Not modelled yet: the INTCPS interrupt controller (a logger; the UART3 IRQ goes nowhere),
PRCM (clocks/resets/power — firmware will poll it), GPMC flash geometry beyond the CS0 alias, SDRC timing, DSS
(display), MMC, USB, I2C (touch controller, audio codec, NFC), the mailbox/DSP. There is no
display output: bring-up is serial-log driven until the DSS is modelled.

    scripts/build-qemu-ngage.sh            # builds qemu-system-arm with -M nokiac6
    qemu-system-arm -M nokiac6,rom=FILE[,entry=ADDR] -serial stdio -d unimp -D c6.log

### Firmware: the RM-718 test workflow

`.github/workflows/nokia-c6-01-firmware.yml` (manual, or Mondays 05:23 UTC) downloads the pinned
RM-718 core firmware — archive.org item `C0_00`, `RM718/RM-718_111.040.1511_79u_prd.core.fpsx`,
128835110 bytes, SHA-1 `3d6a82d4eb80f2c2a0731e20d2a334fbf9838736` (Belle Refresh 111.040.1511) —
extracts the SOS core partition with the repo's own `tools/fiasco.py` + `tools/fw/identity.py`,
builds the desktop QEMU, and smoke-boots the image on `-M nokiac6` for a bounded time. The run's
`nokia-c6-01-rm718-bundle` artifact (`core.bin`, the `-d unimp` boot trace, the UART3 serial log)
is the evidence the next modelling step is chosen from. The first run's raw 60 s trace was 896 MB
(the firmware runs through unmapped space on the scaffold, touching millions of distinct words),
so the workflow also distils `boot-summary.txt` (per-block counts, first distinct accesses, top
PCs, last lines) and trims the packaged `boot.log` to its first 20000 + last 5000 lines; the raw
line/byte counts stay in `firmware.log`. Local equivalent:

    curl -O https://archive.org/download/C0_00/RM718/RM-718_111.040.1511_79u_prd.core.fpsx
    # verify the SHA-1 above; extract SOS+CORE/SOS*CORE as the workflow does
    # (tools/fw/identity.py assemble + inflate_sos, cut to the TRomHeader)
    qemu-system-arm -M nokiac6,rom=core.bin -display none -serial file:serial.log -d unimp -D boot.log

`rom=FILE` is a raw EKA2 core image, loaded at SDRAM base 0x80000000; `entry=` (default
0x80000000) is where the reset PC starts [I: the image layout and entry offset are to be
confirmed from a real RM-718 image — the first trace will show whether the assumption holds].

## Memory map (OMAP3430)

| Address | Block | State |
|---|---|---|
| 0x00000000 | GPMC CS0 flash window | model: ROM copy of the image, image-sized, writes dropped (the `rom=` image XIP; a writable alias corrupted header words and boot escaped to 0xeb000774; a fully writable copy let the entry stub's VA 0x00..0x28 writes persist and boot slid in Thumb at 0xEB010000 — hence the overlay row below) [V run 51152985686] |
| 0x00001000 | context overlay | model: writable RAM copy over VA 0x1000..0x4000, above the ROM (the context struct at image+0x19e4; execution is XIP at VA 0 so `sl` = 0x19e4 lands here) [V disasm dc4(9) assert] |
| 0x00002000 | allocator L2 page | model: split region (prio 3) — RAM buffer for L2 descriptor stores/slot checks, ROM bytes for the dc4 code/table span (offsets 0x04c..0x800); on hardware this VA is RAM and the XIP image is at another VA [V run 51353773140] |
| 0x00004000 | low-VA allocation RAM | model: 0x1c000 RAM over VA 0x4000..0x20000 for the allocator's L1/PT returns [V run 51352588950] |
| 0x80000000 | SDRAM CS0, 256 MB | model: RAM + the `rom=` image [TRM base; size from the phone's spec] |
| 0xEB000000 | X-loader descriptor window | model: 64 KiB RAM with a synthesized tagged list at +0x778 (4/22/13/10/2 chain; the 0x1dbc walk head, built by the X-loader on hardware, never verbatim in core.bin) [V disasm setup A/helper] |
| 0x4806a000 | UART3 (debug console) | model: 16550a mmio, regshift 2 [TRM] |
| 0x48200000 | INTCPS interrupt controller | logger `nokiac6.intcps` [TRM] |
| 0x48000000-0x49ffffff | L4 core/peripheral interconnects (PRCM, GPIO, I2C1-3, McSPI, MMC1-3, USB, DSS/DISPC, mailbox, timers) | logger `nokiac6.l4` [TRM] |
| 0x6d000000 / 0x6e000000 | SDRC / GPMC | logger `nokiac6.emif` [TRM] |
| everything else | — | logger `nokiac6.unmodelled` (9210 idiom) |

## Next steps (evidence-driven, in order)

1. ~~Confirm the load address/entry~~ / ~~ROM vs alias~~ (done, traces 1-3 in State): the
   image is a ROM region at GPMC CS0. Read the poll target out of the latest trace's first
   distinct accesses (the workflow annotation lists up to 40) and model that block's status
   bits (INTCPS/PRCM, shaped by the actual poll as the 9210 ready-bits table was). If the spin
   turns out to be a VA->PA artefact of the missing early page tables, modelling those (or the
   minimal window they point at) comes first.
2. First trace (`-d unimp`): which PRCM/INTCPS registers the early firmware polls. Model the
   INTCPS (the minimum the kernel needs to run with interrupts) and the polled PRCM
   clock/reset status bits, as the 9210's `nokia9210_ready[]` table was built.
3. UART3 output from the bootloader/kernel as the progress signal; then the GPMC flash window
   the core image is read from, and the MMC (user data) region.
4. DSS/display last: until then the phone is headless by design, as the 9210 was on its first
   traces.

## Android

The Android app (`android-9210/`) is 9210-specific and unchanged. A C6-01 app would be a
separate shell app once the board reaches a screen; the AAudio backend and QMP screendump
plumbing carry over.
