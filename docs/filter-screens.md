# Filter screens: peak comparison, combinations and calibrated scale

Moved from the README unchanged. Back to [README](../README.md).

### Reading the peak comparison

In **Filters**, choose **No gap**, **Gap** (between peaks) or **Gap on peak** (0.95 to 1.15 seconds). Each row compares the sampled maximum in the output with the sampled maximum in the noisy input. White dots mark the values being compared. A positive time shift means a later maximum. A negative mV change means a lower maximum.

The four windows are centered on known synthetic pulse locations, each extending 25 samples on either side. Timing comes from the sampled timestamps at 360 Hz, about 2.78 ms per sample. The display rounds to two decimals. It does not estimate between samples. Missing, misaligned, tied or edge maxima suppress that comparison. A complete window after a gap can still show filter restart effects. These differences measure changes to the input and do not score denoising quality or detect heartbeats.


### Compare filter combinations

Open **Filters** and tap **Compare filters**. Tap a row to apply a combination, then hide the table to inspect peaks and traces. HP is 0.5 Hz high-pass, N is a notch matching the selected 50 or 60 Hz interference, and LP is 40 Hz low-pass. Order is HP, N, LP. The original synthetic signal includes the generator's own small variations. Added interference is a 0.15 mV, 0.5 Hz sinusoid and a 0.06 mV mains tone.

With original x, contaminated y and filter F, the three columns are RMS values in mV on the same valid slots.

- Total measures F(y) minus x, including delay and baseline changes.
- Change measures F(x) minus x, isolating filter effects.
- Noise measures F(y) minus F(x), isolating the remaining injected signal.

Each branch starts fresh and resets at gaps. No time alignment, baseline correction or warm-up exclusion is applied. These RMS values are not additive. The peak section separately compares against the noisy input.

### Calibrated scale (opt-in, experimental)

In **Filters**, turn on **Calibrated scale** (default off). The plot then maps time and amplitude through a physical scale of your choosing: 25 or 50 mm/s horizontally and 5, 10 or 20 mm/mV vertically. The plot height always holds a 3 mV band (±1.5 mV around 0) at the chosen gain, so the box grows with finer gains and the page scrolls. A separate reference box draws a 1 mV by 200 ms rectangular pulse and time and voltage rulers with the same mapping functions as the trace, on a visibly separate background, with its labels in text rows outside the drawing. The grid follows the calibrated scale and the caption states the actual grid steps. If the trace does not fit, it is clipped at the plot edges, never squeezed or rescaled: the on-screen text gives the visible time and voltage ranges, says "Showing 0 to X s of 3.00 s" when the width shows less than the whole recording, and discloses any voltage clipping. Pixels per millimetre come from the display-reported x and y DPI, kept separate for the two axes, and the view always shows "Physical scale unverified" with both reported values.

The pixel math (pixels per second and per mV, x and y mapping, visible ranges, rejected inputs) is covered by hand-computed unit tests in `waveform-core` (`CalibratedScaleTest`). Physical size on the glass is **not measured**: DPI values are what the device reports, the rulers confirm nothing, and no physical verification is claimed. This does not make the view suitable for any clinical use.