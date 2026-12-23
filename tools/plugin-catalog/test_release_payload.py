import unittest

from release_payload import payload, whats_new


def release(tag="v1.1.0", abis=("x86_64", "arm64-v8a"), **more):
    base = f"https://github.com/o/r/releases/download/{tag}"
    names = [f"CodeAssist-P-Plugin-{tag[1:]}-{a}.apk" for a in abis]
    assets = [{"name": n, "url": f"{base}/{n}", "size": 10 + i} for i, n in enumerate(names)]
    return {"tagName": tag, "url": f"https://github.com/o/r/releases/tag/{tag}", "body": "- One", "assets": assets,
            "isDraft": False, "isPrerelease": False, **more}


MANIFEST = {"plugin": {"id": "p", "version": "1.1.0", "minHostVersion": "3.51.0", "capabilities": ["net"]}}


class ReleasePayloadTest(unittest.TestCase):
    def test_a_release_becomes_an_entry(self):
        p = payload(release(), MANIFEST)
        self.assertEqual(list(p["abi_downloads"]), ["arm64-v8a", "x86_64"])
        self.assertEqual(p["download_url"], p["abi_downloads"]["arm64-v8a"]["url"])
        self.assertEqual((p["size_bytes"], p["min_host_version"], p["whats_new"]), (11, "3.51.0", "• One"))

    def test_a_release_that_cannot_be_offered_is_refused(self):
        for bad in (release(isPrerelease=True), release(isDraft=True), release(tag="v1.2.0"), release(abis=())):
            with self.assertRaises(ValueError):
                payload(bad, MANIFEST)

    def test_bullets_win_over_the_introduction(self):
        body = ("For CodeAssist 3.51.0 and later.\n\n- **Reformat code** uses `black`\n  on every file\n  - nested\n"
                "* Fixed [a link](https://x) (tyron12233/CodeAssist#1806)\n\n## More\ntext\n")
        self.assertEqual(whats_new(body), "• Reformat code uses black on every file\n• Fixed a link")

    def test_without_bullets_it_is_the_first_paragraph(self):
        self.assertEqual(whats_new("# Title\n\nFirst\nparagraph.\n\nSecond."), "First paragraph.")
        self.assertEqual(whats_new(""), "")

    def test_it_stays_short(self):
        many = whats_new("\n".join(f"- {i} " + "word " * 40 for i in range(20)))
        self.assertLessEqual(len(many), 700)
        self.assertFalse(many.endswith("…"), "whole bullets only")
        one = whats_new("word " * 400)
        self.assertLessEqual(len(one), 700)
        self.assertTrue(one.endswith("…"))


if __name__ == "__main__":
    unittest.main()
