package probe

import "testing"

func TestProbeSuccess(t *testing.T) {
	for _, status := range []int{200, 204, 302, 401, 403, 404, 429, 500} {
		if probeSuccess("/generate_204", status, false) != (status == 204) {
			t.Errorf("connectivity probe: %d", status)
		}
		if probeSuccess("/", status, false) != (status == 200 || status == 204) {
			t.Errorf("ordinary probe: %d", status)
		}
		if probeSuccess("/", status, true) {
			t.Error("region block ignored")
		}
	}
}
