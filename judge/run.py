import os


if __name__ == "__main__":
    # Compiled DMOJ executors inherit process environment variables.
    key = os.environ.pop("DMOJ_JUDGE_KEY", None)
    from dmoj import judge, judgeenv

    if key is not None:
        judgeenv.env["key"] = key
    del key
    raise SystemExit(judge.main())
